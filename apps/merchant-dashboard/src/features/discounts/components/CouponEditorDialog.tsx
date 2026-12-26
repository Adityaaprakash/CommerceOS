import { useRef, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { Plus, Trash2 } from "lucide-react";
import type {
  CouponResponse,
  CreateCouponRequest,
  PromotionRuleDto,
  UpdateCouponRequest,
} from "@commerceos/api-client";
import { Alert, Button, Dialog, Field, Input, Select, Textarea } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { listCatalogProducts } from "../../catalog/api/catalog-api";
import { listCatalogCollections } from "../../catalog/api/collections-api";
import { formatPaiseToInput } from "../../catalog/validation/catalog-money";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  type CouponDiscountTypeValue,
  type CouponStatusValue,
  createCoupon,
  updateCoupon,
} from "../api/coupons-api";
import {
  COUPON_DESCRIPTION_MAX_LENGTH,
  COUPON_DISCOUNT_TYPE_OPTIONS,
  COUPON_NAME_MAX_LENGTH,
  formatBpsToInput,
  isoUtcToIstDateTimeInput,
  istDateTimeInputToIsoUtc,
  PROMOTION_RULE_TYPE_OPTIONS,
  validateCouponAmountFields,
  validateCouponCodeInput,
  validatePositiveOptionalInt,
  validatePromotionRulesClient,
} from "../coupon-format";

function defaultValidFromIst(): string {
  const nowIstMs = Date.now() + 330 * 60 * 1000;
  return new Date(nowIstMs).toISOString().slice(0, 16);
}

export function CouponEditorDialog({
  open,
  coupon,
  onClose,
  onSaved,
  onReloadRequested,
}: {
  readonly open: boolean;
  readonly coupon: CouponResponse | null;
  readonly onClose: () => void;
  readonly onSaved: (saved: CouponResponse) => void;
  readonly onReloadRequested?: () => void;
}) {
  const { apiClient } = useMerchantRuntime();
  const {
    activeTenantId,
    activeWorkspace,
    status: workspaceStatus,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const isEditing = Boolean(coupon?.id);
  const isArchived = coupon?.status === "ARCHIVED";
  const isCodeLocked = isEditing && coupon?.status !== "DRAFT";

  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canReadCatalog = evaluator.hasPermission("CATALOG_READ");

  const [code, setCode] = useState(coupon?.normalizedCode ?? "");
  const [name, setName] = useState(coupon?.name ?? "");
  const [description, setDescription] = useState(coupon?.description ?? "");
  const [discountType, setDiscountType] = useState<CouponDiscountTypeValue>(
    coupon?.discountType ?? "FIXED",
  );
  const [fixedAmount, setFixedAmount] = useState(
    coupon?.discountType === "FIXED" && coupon.discountAmountPaise
      ? formatPaiseToInput(coupon.discountAmountPaise)
      : "",
  );
  const [percentValue, setPercentValue] = useState(
    coupon?.discountType === "PERCENTAGE" ? formatBpsToInput(coupon.discountRateBps) : "",
  );
  const [maxDiscount, setMaxDiscount] = useState(
    coupon?.maxDiscountPaise ? formatPaiseToInput(coupon.maxDiscountPaise) : "",
  );
  const [minSubtotal, setMinSubtotal] = useState(
    coupon?.minSubtotalPaise !== undefined && coupon.minSubtotalPaise !== null
      ? formatPaiseToInput(coupon.minSubtotalPaise)
      : "",
  );
  const [validFromIst, setValidFromIst] = useState(
    coupon?.validFrom ? isoUtcToIstDateTimeInput(coupon.validFrom) : defaultValidFromIst(),
  );
  const [validUntilIst, setValidUntilIst] = useState(
    coupon?.validUntil ? isoUtcToIstDateTimeInput(coupon.validUntil) : "",
  );
  const [usageCap, setUsageCap] = useState(
    coupon?.usageCap !== undefined && coupon.usageCap !== null ? String(coupon.usageCap) : "",
  );
  const [perCustomerCap, setPerCustomerCap] = useState(
    coupon?.perCustomerCap !== undefined && coupon.perCustomerCap !== null
      ? String(coupon.perCustomerCap)
      : "",
  );
  const [verifiedCustomerRequired, setVerifiedCustomerRequired] = useState(
    Boolean(coupon?.verifiedCustomerRequired || coupon?.perCustomerCap),
  );
  const [appliesToAll, setAppliesToAll] = useState(coupon?.appliesToAll ?? true);
  const [status, setStatus] = useState<CouponStatusValue>(coupon?.status ?? "DRAFT");
  const [rules, setRules] = useState<PromotionRuleDto[]>(() => [...(coupon?.rules ?? [])]);

  const [pending, setPending] = useState(false);
  const [staleConflict, setStaleConflict] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const inFlight = useRef(false);

  const productsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).products(), "coupon-picker"] as const,
    queryFn: ({ signal }) => listCatalogProducts(apiClient, { limit: 100 }, signal),
    enabled: Boolean(open && tenantId && canReadCatalog && (!appliesToAll || rules.length > 0)),
    retry: false,
  });

  const collectionsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).collections(), "coupon-picker"] as const,
    queryFn: ({ signal }) => listCatalogCollections(apiClient, { limit: 100 }, signal),
    enabled: Boolean(open && tenantId && canReadCatalog && (!appliesToAll || rules.length > 0)),
    retry: false,
  });

  if (!open) return null;

  const products = productsQuery.data?.items ?? [];
  const collections = collectionsQuery.data?.items ?? [];
  const hasPerCustomerCap = perCustomerCap.trim().length > 0;
  const effectiveVerifiedRequired = hasPerCustomerCap ? true : verifiedCustomerRequired;

  function addRule() {
    setRules((prev) => [...prev, { ruleType: "INCLUDE_PRODUCT" }]);
  }

  function updateRule(index: number, patch: Partial<PromotionRuleDto>) {
    setRules((prev) =>
      prev.map((row, idx) => {
        if (idx !== index) return row;
        const nextType = patch.ruleType ?? row.ruleType;
        if (patch.ruleType && patch.ruleType !== row.ruleType) {
          return { ruleType: nextType };
        }
        return { ...row, ...patch };
      }),
    );
  }

  function removeRule(index: number) {
    setRules((prev) => prev.filter((_, idx) => idx !== index));
  }

  async function handleSubmit() {
    if (inFlight.current || isArchived) return;
    setError(null);
    setStaleConflict(false);

    const codeCheck = validateCouponCodeInput(code);
    if (!codeCheck.ok) {
      setError(codeCheck.error);
      return;
    }
    const trimmedName = name.trim();
    if (!trimmedName) {
      setError("Coupon name is required.");
      return;
    }
    if (trimmedName.length > COUPON_NAME_MAX_LENGTH) {
      setError(`Coupon name must not exceed ${COUPON_NAME_MAX_LENGTH} characters.`);
      return;
    }
    const trimmedDesc = description.trim();
    if (trimmedDesc.length > COUPON_DESCRIPTION_MAX_LENGTH) {
      setError(`Description must not exceed ${COUPON_DESCRIPTION_MAX_LENGTH} characters.`);
      return;
    }

    const amounts = validateCouponAmountFields({
      discountType,
      fixedAmount,
      percentValue,
      maxDiscount,
      minSubtotal,
    });
    if (!amounts.ok) {
      setError(amounts.error);
      return;
    }

    const fromCheck = istDateTimeInputToIsoUtc(validFromIst);
    if (!fromCheck.ok) {
      setError(`Valid from (IST): ${fromCheck.error}`);
      return;
    }
    let validUntilIso: string | undefined;
    if (validUntilIst.trim()) {
      const untilCheck = istDateTimeInputToIsoUtc(validUntilIst);
      if (!untilCheck.ok) {
        setError(`Valid until (IST): ${untilCheck.error}`);
        return;
      }
      if (Date.parse(untilCheck.iso) <= Date.parse(fromCheck.iso)) {
        setError("Valid until must be strictly after Valid from.");
        return;
      }
      validUntilIso = untilCheck.iso;
    }

    const capCheck = validatePositiveOptionalInt(usageCap, "Global usage cap", 1);
    if (!capCheck.ok) {
      setError(capCheck.error);
      return;
    }
    const custCapCheck = validatePositiveOptionalInt(perCustomerCap, "Per-customer cap", 1);
    if (!custCapCheck.ok) {
      setError(custCapCheck.error);
      return;
    }

    const ruleCheck = validatePromotionRulesClient(appliesToAll, rules);
    if (!ruleCheck.ok) {
      setError(ruleCheck.error);
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    inFlight.current = true;
    setPending(true);
    try {
      let saved: CouponResponse;
      if (isEditing && coupon?.id) {
        const shouldSendCode =
          coupon.status === "DRAFT" && codeCheck.code !== coupon.normalizedCode;
        const payload: UpdateCouponRequest = {
          ...(shouldSendCode ? { code: codeCheck.code } : {}),
          name: trimmedName,
          ...(trimmedDesc
            ? { description: trimmedDesc }
            : { clearDescription: Boolean(coupon.description) }),
          discountType,
          ...(discountType === "FIXED" ? { discountAmountPaise: amounts.discountAmountPaise } : {}),
          ...(discountType === "PERCENTAGE"
            ? {
                discountRateBps: amounts.discountRateBps,
                ...(amounts.maxDiscountPaise !== undefined
                  ? { maxDiscountPaise: amounts.maxDiscountPaise }
                  : { clearMaxDiscount: Boolean(coupon.maxDiscountPaise) }),
              }
            : {}),
          ...(amounts.minSubtotalPaise !== undefined
            ? { minSubtotalPaise: amounts.minSubtotalPaise }
            : {
                clearMinSubtotal:
                  coupon.minSubtotalPaise !== undefined && coupon.minSubtotalPaise !== null,
              }),
          validFrom: fromCheck.iso,
          ...(validUntilIso
            ? { validUntil: validUntilIso }
            : { clearValidUntil: Boolean(coupon.validUntil) }),
          ...(capCheck.value !== undefined
            ? { usageCap: capCheck.value }
            : { clearUsageCap: coupon.usageCap !== undefined && coupon.usageCap !== null }),
          ...(custCapCheck.value !== undefined
            ? { perCustomerCap: custCapCheck.value }
            : {
                clearPerCustomerCap:
                  coupon.perCustomerCap !== undefined && coupon.perCustomerCap !== null,
              }),
          appliesToAll,
          verifiedCustomerRequired: effectiveVerifiedRequired,
          status,
          rules,
        };
        saved = await updateCoupon(apiClient, coupon.id, coupon.version ?? 1, payload);
      } else {
        const payload: CreateCouponRequest = {
          code: codeCheck.code,
          name: trimmedName,
          ...(trimmedDesc ? { description: trimmedDesc } : {}),
          discountType,
          ...(discountType === "FIXED" ? { discountAmountPaise: amounts.discountAmountPaise } : {}),
          ...(discountType === "PERCENTAGE"
            ? {
                discountRateBps: amounts.discountRateBps,
                ...(amounts.maxDiscountPaise !== undefined
                  ? { maxDiscountPaise: amounts.maxDiscountPaise }
                  : {}),
              }
            : {}),
          ...(amounts.minSubtotalPaise !== undefined
            ? { minSubtotalPaise: amounts.minSubtotalPaise }
            : {}),
          currency: "INR",
          validFrom: fromCheck.iso,
          ...(validUntilIso ? { validUntil: validUntilIso } : {}),
          ...(capCheck.value !== undefined ? { usageCap: capCheck.value } : {}),
          ...(custCapCheck.value !== undefined ? { perCustomerCap: custCapCheck.value } : {}),
          appliesToAll,
          verifiedCustomerRequired: effectiveVerifiedRequired,
          status,
          rules,
        };
        saved = await createCoupon(apiClient, payload);
      }
      if (!isScopeCurrent(scope)) return;
      onSaved(saved);
      onClose();
    } catch (caught) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(caught) && caught.status === 412) {
        setStaleConflict(true);
      }
      setError(getMerchantErrorMessage(caught));
    } finally {
      release();
      inFlight.current = false;
      if (isScopeCurrent(scope)) setPending(false);
    }
  }

  return (
    <Dialog
      open={open}
      onClose={() => {
        if (!pending) onClose();
      }}
      title={isEditing ? `Edit coupon ${coupon?.normalizedCode ?? ""}` : "Create coupon"}
      description="All discount amounts, percentage basis points, eligibility rules, and schedule windows are enforced by the backend."
      footer={
        <>
          <Button variant="outline" onClick={onClose} disabled={pending}>
            Cancel
          </Button>
          {!isArchived ? (
            <Button onClick={() => void handleSubmit()} loading={pending}>
              {isEditing ? "Save changes" : "Create coupon"}
            </Button>
          ) : null}
        </>
      }
    >
      <div className="space-y-4">
        {isArchived ? (
          <Alert tone="warning" title="Archived coupon is immutable">
            Archived coupons preserve historical redemption integrity and cannot be modified or
            reactivated.
          </Alert>
        ) : null}

        {staleConflict ? (
          <Alert
            tone="warning"
            title="Coupon modified concurrently"
            action={
              onReloadRequested ? (
                <Button variant="outline" size="sm" onClick={onReloadRequested}>
                  Reload latest
                </Button>
              ) : undefined
            }
          >
            Another user updated this coupon (ETag mismatch). Refresh before saving again.
          </Alert>
        ) : null}

        {error && !staleConflict ? (
          <Alert tone="danger" title="Could not save coupon">
            {error}
          </Alert>
        ) : null}

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field
            label="Coupon code"
            required
            description={
              isCodeLocked
                ? "Active coupon codes cannot be renamed; archive instead."
                : "3–32 chars (A–Z, 0–9, '-', '_'), auto-uppercased."
            }
          >
            <Input
              value={code}
              maxLength={32}
              disabled={pending || isArchived || isCodeLocked}
              className="font-mono uppercase placeholder:normal-case"
              placeholder="e.g. SAVE200"
              onChange={(e) => setCode(e.target.value.toUpperCase())}
            />
          </Field>
          <Field label="Lifecycle status" required>
            <Select
              aria-label="Lifecycle status"
              value={status}
              disabled={pending || isArchived}
              onChange={(e) => setStatus(e.target.value as CouponStatusValue)}
            >
              <option value="DRAFT">Draft</option>
              <option value="ACTIVE">Active</option>
              {isEditing ? <option value="ARCHIVED">Archived (immutable)</option> : null}
            </Select>
          </Field>
        </div>

        <Field
          label="Display name"
          required
          description="Internal merchant label (up to 120 chars)."
        >
          <Input
            value={name}
            maxLength={COUPON_NAME_MAX_LENGTH}
            disabled={pending || isArchived}
            placeholder="e.g. Republic Day ₹200 Off"
            onChange={(e) => setName(e.target.value)}
          />
        </Field>

        <Field label="Description (optional)">
          <Textarea
            value={description}
            maxLength={COUPON_DESCRIPTION_MAX_LENGTH}
            rows={2}
            disabled={pending || isArchived}
            placeholder="Eligibility notes for workspace operators"
            onChange={(e) => setDescription(e.target.value)}
          />
        </Field>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field label="Discount type" required>
            <Select
              aria-label="Discount type"
              value={discountType}
              disabled={pending || isArchived}
              onChange={(e) => setDiscountType(e.target.value as CouponDiscountTypeValue)}
            >
              {COUPON_DISCOUNT_TYPE_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </Select>
          </Field>
          <Field label="Minimum subtotal (INR, optional)">
            <Input
              type="text"
              inputMode="decimal"
              className="font-mono"
              disabled={pending || isArchived}
              placeholder="e.g. 999.00"
              value={minSubtotal}
              onChange={(e) => setMinSubtotal(e.target.value)}
            />
          </Field>
        </div>

        {discountType === "FIXED" ? (
          <Field label="Fixed discount amount (INR)" required>
            <Input
              type="text"
              inputMode="decimal"
              className="font-mono"
              disabled={pending || isArchived}
              placeholder="e.g. 200.00"
              value={fixedAmount}
              onChange={(e) => setFixedAmount(e.target.value)}
            />
          </Field>
        ) : discountType === "PERCENTAGE" ? (
          <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
            <Field label="Percentage off (%)" required description="0.01%–100% (up to 2 decimals).">
              <Input
                type="text"
                inputMode="decimal"
                className="font-mono"
                disabled={pending || isArchived}
                placeholder="e.g. 10 or 12.5"
                value={percentValue}
                onChange={(e) => setPercentValue(e.target.value)}
              />
            </Field>
            <Field label="Max discount cap (INR, optional)">
              <Input
                type="text"
                inputMode="decimal"
                className="font-mono"
                disabled={pending || isArchived}
                placeholder="e.g. 500.00"
                value={maxDiscount}
                onChange={(e) => setMaxDiscount(e.target.value)}
              />
            </Field>
          </div>
        ) : (
          <Alert tone="info" title="Free shipping promotion">
            Waives shipping charges when order eligibility rules match. No merchandise discount
            value applies.
          </Alert>
        )}

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field
            label="Valid from (IST · UTC+05:30)"
            required
            description="Stored canonically as UTC on the server."
          >
            <Input
              type="datetime-local"
              disabled={pending || isArchived}
              value={validFromIst}
              onChange={(e) => setValidFromIst(e.target.value)}
            />
          </Field>
          <Field
            label="Valid until (IST · optional)"
            description="Leave blank for no scheduled expiration."
          >
            <Input
              type="datetime-local"
              disabled={pending || isArchived}
              value={validUntilIst}
              onChange={(e) => setValidUntilIst(e.target.value)}
            />
          </Field>
        </div>

        <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
          <Field
            label="Global usage cap (optional)"
            description="Cannot be lowered below reserved + redeemed count."
          >
            <Input
              type="text"
              inputMode="numeric"
              className="font-mono"
              disabled={pending || isArchived}
              placeholder="Unlimited"
              value={usageCap}
              onChange={(e) => setUsageCap(e.target.value)}
            />
          </Field>
          <Field
            label="Per-customer cap (optional)"
            description="Enforces verified shopper identity automatically."
          >
            <Input
              type="text"
              inputMode="numeric"
              className="font-mono"
              disabled={pending || isArchived}
              placeholder="Unlimited"
              value={perCustomerCap}
              onChange={(e) => setPerCustomerCap(e.target.value)}
            />
          </Field>
        </div>

        <div className="space-y-2 rounded-[8px] border border-border bg-surface-subtle/40 p-3 text-sm">
          <label className="flex items-start gap-2">
            <input
              type="checkbox"
              className="mt-1 h-4 w-4 rounded border-border"
              checked={effectiveVerifiedRequired}
              disabled={pending || isArchived || hasPerCustomerCap}
              onChange={(e) => setVerifiedCustomerRequired(e.target.checked)}
            />
            <span>
              <span className="font-medium text-ink">Verified customer account required</span>
              <span className="block text-xs text-ink-muted">
                {hasPerCustomerCap
                  ? "Locked on because a per-customer usage cap is configured."
                  : "Blocks anonymous guest checkout from redeeming this code."}
              </span>
            </span>
          </label>
          <label className="flex items-start gap-2">
            <input
              type="checkbox"
              className="mt-1 h-4 w-4 rounded border-border"
              checked={appliesToAll}
              disabled={pending || isArchived}
              onChange={(e) => setAppliesToAll(e.target.checked)}
            />
            <span>
              <span className="font-medium text-ink">Applies to all catalog items</span>
              <span className="block text-xs text-ink-muted">
                Uncheck to restrict this coupon using explicit product/collection include rules.
              </span>
            </span>
          </label>
        </div>

        <div className="space-y-2 rounded-[8px] border border-border p-3">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div>
              <p className="text-xs font-semibold text-ink">
                Promotion scope rules ({rules.length})
              </p>
              <p className="text-[11px] text-ink-muted">
                Supports product/collection include &amp; exclude rules enforced atomically.
              </p>
            </div>
            {!isArchived ? (
              <Button
                type="button"
                variant="outline"
                size="sm"
                onClick={addRule}
                disabled={pending}
              >
                <Plus className="h-3.5 w-3.5" aria-hidden="true" />
                Add rule
              </Button>
            ) : null}
          </div>

          {rules.length === 0 ? (
            <p className="text-xs text-ink-muted">
              {appliesToAll
                ? "No exclusions configured — applies across all eligible items."
                : "Add at least one Include product or Include collection rule."}
            </p>
          ) : (
            <ul className="space-y-2">
              {rules.map((rule, idx) => {
                const isProd =
                  rule.ruleType === "INCLUDE_PRODUCT" || rule.ruleType === "EXCLUDE_PRODUCT";
                const currentId = isProd ? (rule.productId ?? "") : (rule.collectionId ?? "");
                return (
                  <li
                    key={`${rule.ruleType}-${idx}`}
                    className="flex flex-col gap-2 rounded-[6px] border border-border/70 bg-surface-subtle/30 p-2 sm:flex-row sm:items-center"
                  >
                    <Select
                      aria-label={`Rule type ${idx + 1}`}
                      className="sm:w-48"
                      value={rule.ruleType}
                      disabled={pending || isArchived}
                      onChange={(e) =>
                        updateRule(idx, {
                          ruleType: e.target.value as PromotionRuleDto["ruleType"],
                        })
                      }
                    >
                      {PROMOTION_RULE_TYPE_OPTIONS.map((opt) => (
                        <option key={opt.value} value={opt.value}>
                          {opt.label}
                        </option>
                      ))}
                    </Select>

                    {canReadCatalog ? (
                      <Select
                        aria-label={`Rule target ${idx + 1}`}
                        className="flex-1"
                        value={currentId}
                        disabled={pending || isArchived}
                        onChange={(e) =>
                          updateRule(
                            idx,
                            isProd
                              ? { productId: e.target.value || undefined }
                              : { collectionId: e.target.value || undefined },
                          )
                        }
                      >
                        <option value="">
                          {isProd ? "Select product…" : "Select collection…"}
                        </option>
                        {isProd
                          ? products.map((p) => (
                              <option key={p.id} value={p.id}>
                                {p.title} ({p.slug})
                              </option>
                            ))
                          : collections.map((c) => (
                              <option key={c.id} value={c.id}>
                                {c.title} ({c.slug})
                              </option>
                            ))}
                      </Select>
                    ) : (
                      <Input
                        aria-label={`Rule target ID ${idx + 1}`}
                        className="flex-1 font-mono text-xs"
                        placeholder={isProd ? "Product UUID" : "Collection UUID"}
                        value={currentId}
                        disabled={pending || isArchived}
                        onChange={(e) =>
                          updateRule(
                            idx,
                            isProd
                              ? { productId: e.target.value.trim() || undefined }
                              : { collectionId: e.target.value.trim() || undefined },
                          )
                        }
                      />
                    )}

                    {!isArchived ? (
                      <Button
                        type="button"
                        variant="ghost"
                        size="sm"
                        aria-label={`Remove rule ${idx + 1}`}
                        disabled={pending}
                        onClick={() => removeRule(idx)}
                      >
                        <Trash2 className="h-4 w-4 text-ink-muted" aria-hidden="true" />
                      </Button>
                    ) : null}
                  </li>
                );
              })}
            </ul>
          )}
        </div>
      </div>
    </Dialog>
  );
}
