import { type FormEvent, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import type {
  AddonDefinitionResponse,
  AddonValidationSchemaDto,
  CreateAddonRequest,
  UpdateAddonRequest,
} from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  Dialog,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  type CatalogAddonType,
  createCatalogAddon,
  listCatalogAddons,
  updateCatalogAddon,
} from "../api/addons-api";
import { listCatalogProducts, listProductVariants } from "../api/catalog-api";
import {
  ADDON_TYPE_OPTIONS,
  type AddonTextCharacterClass,
  formatAddonTypeLabel,
  getCharacterClassMeta,
  isEntitlementBlockedError,
  isValidAddonCode,
  MAX_ADDON_LABEL_LENGTH,
  MAX_ADDON_TEXT_GRAPHEMES,
  TEXT_CHARACTER_CLASS_OPTIONS,
} from "../validation/addon-validation";
import { formatMinorInr, formatPaiseToInput, parseInrToPaise } from "../validation/catalog-money";

export interface AddonDefinitionDialogProps {
  readonly open: boolean;
  readonly onClose: () => void;
  readonly tenantId: string;
  readonly currentProductId?: string;
  readonly readOnly: boolean;
}

interface ComponentVariantOption {
  readonly variantId: string;
  readonly label: string;
  readonly sku: string;
}

export function AddonDefinitionDialog({
  open,
  onClose,
  tenantId,
  currentProductId,
  readOnly,
}: AddonDefinitionDialogProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [typeFilter, setTypeFilter] = useState<CatalogAddonType | "">("");
  const [editing, setEditing] = useState<AddonDefinitionResponse | null>(null);

  const [code, setCode] = useState("");
  const [type, setType] = useState<CatalogAddonType>("TEXT");
  const [label, setLabel] = useState("");
  const [priceInr, setPriceInr] = useState("0.00");
  const [active, setActive] = useState(true);
  const [minGraphemes, setMinGraphemes] = useState("1");
  const [maxGraphemes, setMaxGraphemes] = useState("16");
  const [characterClass, setCharacterClass] = useState<AddonTextCharacterClass>(
    "PRINT_LATIN_UPPER_DIGITS",
  );
  const [uppercaseFold, setUppercaseFold] = useState(false);
  const [minDigits, setMinDigits] = useState("1");
  const [maxDigits, setMaxDigits] = useState("2");
  const [componentVariantId, setComponentVariantId] = useState("");

  const [saving, setSaving] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);

  const addonsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "addons",
      "list",
      typeFilter || "ALL",
    ] as const,
    queryFn: ({ signal }) =>
      listCatalogAddons(
        apiClient,
        { ...(typeFilter ? { type: typeFilter } : {}), limit: 100 },
        signal,
      ),
    enabled: open && Boolean(tenantId),
  });

  // Load tenant-scoped active variants for human-readable OPTION_COMPONENT linking (no stock mutation)
  const componentOptionsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "addons",
      "componentCandidates",
      currentProductId ?? "all",
    ] as const,
    queryFn: async ({ signal }) => {
      const productsPage = await listCatalogProducts(apiClient, { limit: 100 }, signal);
      const eligibleProducts = (productsPage.items ?? []).filter(
        (p) => p.id && p.status !== "ARCHIVED" && p.id !== currentProductId,
      );
      const out: ComponentVariantOption[] = [];
      for (const prod of eligibleProducts) {
        if (!prod.id) continue;
        const vars = await listProductVariants(apiClient, prod.id, signal);
        for (const v of vars.items ?? []) {
          if (
            v.id &&
            v.active &&
            v.currency === "INR" &&
            typeof v.weightG === "number" &&
            v.weightG > 0
          ) {
            out.push({
              variantId: v.id,
              sku: v.sku ?? v.id,
              label: `${prod.title} — ${v.sku} (${typeof v.pricePaise === "number" ? formatMinorInr(v.pricePaise) : "INR"})`,
            });
          }
        }
      }
      return out;
    },
    enabled: open && Boolean(tenantId) && type === "OPTION_COMPONENT",
  });

  const addons = useMemo(() => addonsQuery.data?.items ?? [], [addonsQuery.data?.items]);
  const componentOptions = useMemo(
    () => componentOptionsQuery.data ?? [],
    [componentOptionsQuery.data],
  );

  function resetForm() {
    setEditing(null);
    setCode("");
    setType("TEXT");
    setLabel("");
    setPriceInr("0.00");
    setActive(true);
    setMinGraphemes("1");
    setMaxGraphemes("16");
    setCharacterClass("PRINT_LATIN_UPPER_DIGITS");
    setUppercaseFold(false);
    setMinDigits("1");
    setMaxDigits("2");
    setComponentVariantId("");
  }

  function startEdit(def: AddonDefinitionResponse) {
    setEditing(def);
    setCode(def.code ?? "");
    setType(def.type ?? "TEXT");
    setLabel(def.label ?? "");
    setPriceInr(typeof def.pricePaise === "number" ? formatPaiseToInput(def.pricePaise) : "0.00");
    setActive(Boolean(def.active));
    setMinGraphemes(String(def.validationSchema?.minGraphemes ?? 1));
    setMaxGraphemes(String(def.validationSchema?.maxGraphemes ?? MAX_ADDON_TEXT_GRAPHEMES));
    setCharacterClass(def.validationSchema?.characterClass ?? "PRINT_LATIN_UPPER_DIGITS");
    setUppercaseFold(Boolean(def.validationSchema?.uppercaseFold));
    setMinDigits(String(def.validationSchema?.minDigits ?? 1));
    setMaxDigits(String(def.validationSchema?.maxDigits ?? 2));
    setComponentVariantId(def.componentVariantId ?? "");
    setFeedback(null);
  }

  async function refreshAddonCaches() {
    await queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).all, "addons"],
    });
    if (currentProductId) {
      await queryClient.invalidateQueries({
        queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(currentProductId), "addons"],
      });
    }
  }

  async function handleSubmit(event: FormEvent) {
    event.preventDefault();
    if (readOnly || saving || !tenantId) return;

    if (!editing && !isValidAddonCode(code)) {
      setFeedback({
        tone: "danger",
        title: "Invalid add-on code",
        message: "Use 2–64 lowercase ASCII letters, digits, '-' or '_'.",
      });
      return;
    }
    const trimmedLabel = label.trim();
    if (!trimmedLabel || trimmedLabel.length > MAX_ADDON_LABEL_LENGTH) {
      setFeedback({
        tone: "danger",
        title: "Invalid add-on label",
        message: `Label is required and must not exceed ${MAX_ADDON_LABEL_LENGTH} characters.`,
      });
      return;
    }
    const parsedPrice = parseInrToPaise(priceInr, { allowZero: true });
    if (!parsedPrice.ok) {
      setFeedback({
        tone: "danger",
        title: "Invalid price",
        message: parsedPrice.error,
      });
      return;
    }

    let validationSchema: AddonValidationSchemaDto | undefined;
    if (type === "TEXT") {
      const minG = Number.parseInt(minGraphemes, 10);
      const maxG = Number.parseInt(maxGraphemes, 10);
      if (
        !Number.isInteger(minG) ||
        !Number.isInteger(maxG) ||
        minG < 1 ||
        maxG > MAX_ADDON_TEXT_GRAPHEMES ||
        minG > maxG
      ) {
        setFeedback({
          tone: "danger",
          title: "Invalid grapheme bounds",
          message: `Set minimum and maximum graphemes between 1 and ${MAX_ADDON_TEXT_GRAPHEMES} (min <= max).`,
        });
        return;
      }
      validationSchema = {
        minGraphemes: minG,
        maxGraphemes: maxG,
        characterClass,
        uppercaseFold,
      };
    } else if (type === "NUMBER") {
      const minD = Number.parseInt(minDigits, 10);
      const maxD = Number.parseInt(maxDigits, 10);
      if (
        !Number.isInteger(minD) ||
        !Number.isInteger(maxD) ||
        minD < 1 ||
        maxD > 2 ||
        minD > maxD
      ) {
        setFeedback({
          tone: "danger",
          title: "Invalid digit bounds",
          message: "NUMBER add-ons support 1 to 2 ASCII digits (min <= max).",
        });
        return;
      }
      validationSchema = {
        minDigits: minD,
        maxDigits: maxD,
      };
    } else if (type === "OPTION_COMPONENT" && !componentVariantId) {
      setFeedback({
        tone: "danger",
        title: "Component SKU required",
        message: "Select an active tenant SKU variant to back this option component.",
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);

    try {
      if (editing?.id && typeof editing.version === "number") {
        const patch: UpdateAddonRequest = {
          label: trimmedLabel,
          pricePaise: parsedPrice.paise,
          ...(type === "OPTION_COMPONENT" ? { componentVariantId } : { validationSchema }),
          active,
        };
        const updated = await updateCatalogAddon(apiClient, editing.id, editing.version, patch);
        if (!isScopeCurrent(scope)) return;
        resetForm();
        await refreshAddonCaches();
        setFeedback({
          tone: "success",
          title: "Add-on updated",
          message: `Saved "${updated.label}" (v${updated.version}) at ${formatMinorInr(updated.pricePaise ?? parsedPrice.paise)}.`,
        });
      } else {
        const payload: CreateAddonRequest = {
          code: code.trim().toLowerCase(),
          type,
          label: trimmedLabel,
          pricePaise: parsedPrice.paise,
          currency: "INR",
          ...(type === "OPTION_COMPONENT" ? { componentVariantId } : { validationSchema }),
          active,
        };
        const created = await createCatalogAddon(apiClient, payload);
        if (!isScopeCurrent(scope)) return;
        resetForm();
        await refreshAddonCaches();
        setFeedback({
          tone: "success",
          title: "Add-on created",
          message: `Created "${created.label}" (${created.code}).`,
        });
      }
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isEntitlementBlockedError(err)) {
        // Keep form values intact so user doesn't lose entered data
        setFeedback({
          tone: "warning",
          title: "Add-on creation restricted by entitlement policy",
          message:
            "POST /api/v1/merchant/addons is blocked by FailClosedEntitlementChecker (feature_addons_enabled) until Phase 10E billing and usage counters are enabled. Existing add-on definitions can still be edited.",
        });
        return;
      }
      if (isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED") {
        setFeedback({
          tone: "warning",
          title: "Add-on changed elsewhere",
          message:
            "This add-on definition was updated since you loaded it. Reload the list before retrying.",
          showReload: true,
        });
        return;
      }
      setFeedback({
        tone: "danger",
        title: "Unable to save add-on",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  function handleClose() {
    if (saving) return;
    resetForm();
    setFeedback(null);
    onClose();
  }

  return (
    <Dialog
      open={open}
      onClose={handleClose}
      title="Workspace add-on definitions"
      description="Manage reusable TEXT, NUMBER, and stock-backed OPTION_COMPONENT definitions. Add-on codes and types are immutable to preserve historical orders."
      className="max-w-3xl"
      footer={
        <Button variant="outline" onClick={handleClose} disabled={saving}>
          Close
        </Button>
      }
    >
      <div className="space-y-5">
        {feedback ? (
          <Alert
            tone={feedback.tone}
            title={feedback.title}
            action={
              feedback.showReload ? (
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => {
                    setFeedback(null);
                    void refreshAddonCaches();
                  }}
                >
                  Reload
                </Button>
              ) : (
                <Button variant="ghost" size="sm" onClick={() => setFeedback(null)}>
                  Dismiss
                </Button>
              )
            }
          >
            {feedback.message}
          </Alert>
        ) : null}

        {!readOnly ? (
          <form
            onSubmit={(e) => void handleSubmit(e)}
            className="space-y-4 rounded-[8px] border border-border bg-surface-subtle/50 p-4"
            noValidate
          >
            <div className="flex flex-wrap items-center justify-between gap-2">
              <h3 className="text-sm font-semibold text-ink">
                {editing ? `Edit "${editing.label}" (${editing.code})` : "New add-on definition"}
              </h3>
              {editing ? (
                <Button type="button" variant="ghost" size="sm" onClick={resetForm}>
                  Cancel edit
                </Button>
              ) : null}
            </div>

            {!editing ? (
              <Alert tone="info" title="Entitlement notice for new add-ons">
                Creating new add-ons calls <code>POST /api/v1/merchant/addons</code>, which fails
                closed (<code>403</code>) until Phase 10E enables{" "}
                <code>feature_addons_enabled</code>. Editing existing definitions works immediately.
              </Alert>
            ) : null}

            <div className="grid gap-3 sm:grid-cols-2">
              <Field
                label="Add-on code"
                required
                description={
                  editing ? "Immutable after creation." : "Lowercase ASCII, digits, '-' or '_'."
                }
              >
                <Input
                  value={code}
                  maxLength={64}
                  disabled={saving || Boolean(editing)}
                  onChange={(e) => setCode(e.target.value.toLowerCase())}
                  placeholder="e.g., gift_note"
                />
              </Field>
              <Field
                label="Add-on type"
                required
                description={editing ? "Immutable after creation." : "Closed backend enum."}
              >
                <Select
                  value={type}
                  disabled={saving || Boolean(editing)}
                  onChange={(e) => setType(e.target.value as CatalogAddonType)}
                >
                  {ADDON_TYPE_OPTIONS.map((opt) => (
                    <option key={opt.value} value={opt.value}>
                      {opt.label}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Display label" required>
                <Input
                  value={label}
                  maxLength={MAX_ADDON_LABEL_LENGTH}
                  disabled={saving}
                  onChange={(e) => setLabel(e.target.value)}
                  placeholder="e.g., Monogram Engraving"
                />
              </Field>
              <Field
                label="Price (INR)"
                required
                description="0.00 allowed for free customization."
              >
                <Input
                  value={priceInr}
                  inputMode="decimal"
                  disabled={saving}
                  onChange={(e) => setPriceInr(e.target.value)}
                  placeholder="e.g., 150.00"
                />
              </Field>
            </div>

            {type === "TEXT" ? (
              <div className="grid gap-3 rounded-[6px] border border-border bg-surface p-3 sm:grid-cols-[1fr_1fr_1.75fr]">
                <Field label="Min graphemes">
                  <Input
                    type="number"
                    min={1}
                    max={MAX_ADDON_TEXT_GRAPHEMES}
                    value={minGraphemes}
                    disabled={saving}
                    onChange={(e) => setMinGraphemes(e.target.value)}
                  />
                </Field>
                <Field label="Max graphemes">
                  <Input
                    type="number"
                    min={1}
                    max={MAX_ADDON_TEXT_GRAPHEMES}
                    value={maxGraphemes}
                    disabled={saving}
                    onChange={(e) => setMaxGraphemes(e.target.value)}
                  />
                </Field>
                <Field label="Character class policy">
                  <Select
                    value={characterClass}
                    disabled={saving}
                    onChange={(e) => {
                      const nextClass = e.target.value as AddonTextCharacterClass;
                      setCharacterClass(nextClass);
                      if (nextClass !== "PRINT_LATIN_UPPER_DIGITS") {
                        setUppercaseFold(false);
                      }
                    }}
                  >
                    {TEXT_CHARACTER_CLASS_OPTIONS.map((opt) => (
                      <option key={opt.value} value={opt.value}>
                        {opt.label}
                      </option>
                    ))}
                  </Select>
                </Field>
                <div className="sm:col-span-3">
                  <Checkbox
                    checked={uppercaseFold}
                    disabled={saving || characterClass !== "PRINT_LATIN_UPPER_DIGITS"}
                    onChange={(e) => setUppercaseFold(e.target.checked)}
                    label="Fold lowercase ASCII letters to uppercase"
                    description="Applies only when using the Uppercase Latin & digits policy."
                  />
                </div>
              </div>
            ) : null}

            {type === "NUMBER" ? (
              <div className="grid gap-3 rounded-[6px] border border-border bg-surface p-3 sm:grid-cols-2">
                <Field label="Min ASCII digits (1–2)">
                  <Select
                    value={minDigits}
                    disabled={saving}
                    onChange={(e) => setMinDigits(e.target.value)}
                  >
                    <option value="1">1 digit</option>
                    <option value="2">2 digits</option>
                  </Select>
                </Field>
                <Field label="Max ASCII digits (1–2)">
                  <Select
                    value={maxDigits}
                    disabled={saving}
                    onChange={(e) => setMaxDigits(e.target.value)}
                  >
                    <option value="1">1 digit</option>
                    <option value="2">2 digits</option>
                  </Select>
                </Field>
              </div>
            ) : null}

            {type === "OPTION_COMPONENT" ? (
              <div className="rounded-[6px] border border-border bg-surface p-3">
                <Field
                  label="Stock-backed component SKU"
                  required
                  description="Links to an active, non-archived variant in this workspace. Inventory balances and reservations remain owned by Phase 9C."
                >
                  {componentOptionsQuery.isLoading ? (
                    <Skeleton className="h-10 w-full" />
                  ) : (
                    <Select
                      value={componentVariantId}
                      disabled={saving}
                      onChange={(e) => setComponentVariantId(e.target.value)}
                    >
                      <option value="">Select component SKU…</option>
                      {editing?.componentVariantId &&
                      !componentOptions.some((o) => o.variantId === editing.componentVariantId) ? (
                        <option value={editing.componentVariantId}>
                          Current SKU: {editing.componentSku ?? editing.componentVariantId}
                        </option>
                      ) : null}
                      {componentOptions.map((opt) => (
                        <option key={opt.variantId} value={opt.variantId}>
                          {opt.label}
                        </option>
                      ))}
                    </Select>
                  )}
                </Field>
              </div>
            ) : null}

            <div className="flex flex-wrap items-center justify-between gap-2">
              <Checkbox
                checked={active}
                disabled={saving}
                onChange={(e) => setActive(e.target.checked)}
                label="Active definition"
                description="Cannot deactivate while required by a PUBLISHED product."
              />
              <Button type="submit" variant="primary" size="sm" loading={saving}>
                {editing ? "Save add-on" : "Create add-on"}
              </Button>
            </div>
          </form>
        ) : null}

        <div className="flex flex-wrap items-center justify-between gap-2">
          <p className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
            Existing definitions ({addons.length})
          </p>
          <div className="min-w-[160px]">
            <label htmlFor="addon-def-type-filter" className="sr-only">
              Filter definitions by type
            </label>
            <Select
              id="addon-def-type-filter"
              className="min-h-9 py-1 text-xs"
              value={typeFilter}
              onChange={(e) => setTypeFilter(e.target.value as CatalogAddonType | "")}
            >
              <option value="">All types</option>
              {ADDON_TYPE_OPTIONS.map((opt) => (
                <option key={opt.value} value={opt.value}>
                  {opt.label}
                </option>
              ))}
            </Select>
          </div>
        </div>

        {addonsQuery.isLoading ? (
          <div className="space-y-2">
            <Skeleton className="h-14 w-full" />
            <Skeleton className="h-14 w-full" />
          </div>
        ) : addonsQuery.isError ? (
          <ErrorState
            title="Unable to load add-on definitions"
            description={getMerchantErrorMessage(addonsQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void addonsQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : addons.length === 0 ? (
          <EmptyState
            title="No add-on definitions"
            description="No workspace add-on definitions match the current filter."
          />
        ) : (
          <div className="divide-y divide-border rounded-[8px] border border-border">
            {addons.map((def) => {
              const ccMeta = getCharacterClassMeta(def.validationSchema?.characterClass);
              return (
                <div
                  key={def.id}
                  className="flex flex-wrap items-start justify-between gap-3 px-4 py-3 text-sm"
                >
                  <div className="min-w-0 space-y-1">
                    <div className="flex flex-wrap items-center gap-2">
                      <span className="font-medium text-ink">{def.label}</span>
                      <Badge tone="neutral">{formatAddonTypeLabel(def.type)}</Badge>
                      <Badge tone={def.active ? "success" : "warning"}>
                        {def.active ? "Active" : "Inactive"}
                      </Badge>
                    </div>
                    <p className="font-mono text-xs text-ink-muted">
                      {def.code} ·{" "}
                      {typeof def.pricePaise === "number"
                        ? formatMinorInr(def.pricePaise)
                        : "₹0.00"}{" "}
                      · v{def.version}
                      {def.componentSku ? ` · SKU: ${def.componentSku}` : ""}
                    </p>
                    {def.type === "TEXT" ? (
                      <p className="text-xs text-ink-muted">
                        {def.validationSchema?.minGraphemes ?? 1}–
                        {def.validationSchema?.maxGraphemes ?? MAX_ADDON_TEXT_GRAPHEMES} graphemes ·{" "}
                        {ccMeta.label}
                        {def.validationSchema?.uppercaseFold ? " · auto-uppercase" : ""}
                      </p>
                    ) : def.type === "NUMBER" ? (
                      <p className="text-xs text-ink-muted">
                        {def.validationSchema?.minDigits ?? 1}–
                        {def.validationSchema?.maxDigits ?? 2} ASCII digits (leading zeros kept)
                      </p>
                    ) : null}
                  </div>
                  {!readOnly ? (
                    <Button variant="outline" size="sm" onClick={() => startEdit(def)}>
                      Edit
                    </Button>
                  ) : null}
                </div>
              );
            })}
          </div>
        )}
      </div>
    </Dialog>
  );
}
