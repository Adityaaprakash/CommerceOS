import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { ArrowDown, ArrowUp, Plus, Trash2 } from "lucide-react";
import type {
  AddonDefinitionResponse,
  ProductAddonBindingResponse,
  ProductAddonConstraintsDto,
} from "@commerceos/api-client";
import {
  Alert,
  Badge,
  Button,
  Checkbox,
  EmptyState,
  ErrorState,
  Field,
  Input,
  Select,
  Skeleton,
} from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getProductAddons, listCatalogAddons, replaceProductAddons } from "../api/addons-api";
import { listProductVariants } from "../api/catalog-api";
import {
  type AddonTextCharacterClass,
  formatAddonTypeLabel,
  getAllowedCharacterClassOverrides,
  MAX_ADDON_TEXT_GRAPHEMES,
  MAX_ADDONS_PER_PRODUCT,
  validateBindingConstraintOverrides,
} from "../validation/addon-validation";
import { formatMinorInr } from "../validation/catalog-money";
import { AddonDefinitionDialog } from "./AddonDefinitionDialog";
import { ProductCustomizationPreview } from "./ProductCustomizationPreview";

export interface ProductCustomizationSectionProps {
  readonly tenantId: string;
  readonly productId: string;
  readonly productVersion: number;
  readonly isArchived: boolean;
  readonly readOnly: boolean;
  readonly onProductVersionChange: (nextVersion: number) => void;
  readonly onDirtyChange?: (dirty: boolean) => void;
}

function cleanConstraints(constraints: ProductAddonConstraintsDto): ProductAddonConstraintsDto {
  return {
    required: Boolean(constraints.required),
    ...(constraints.maxGraphemesOverride !== undefined
      ? { maxGraphemesOverride: constraints.maxGraphemesOverride }
      : {}),
    ...(constraints.characterClassOverride !== undefined
      ? { characterClassOverride: constraints.characterClassOverride }
      : {}),
    ...(constraints.minDigitsOverride !== undefined
      ? { minDigitsOverride: constraints.minDigitsOverride }
      : {}),
    ...(constraints.maxDigitsOverride !== undefined
      ? { maxDigitsOverride: constraints.maxDigitsOverride }
      : {}),
  };
}

export function ProductCustomizationSection({
  tenantId,
  productId,
  productVersion,
  isArchived,
  readOnly,
  onProductVersionChange,
  onDirtyChange,
}: ProductCustomizationSectionProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [defDialogOpen, setDefDialogOpen] = useState(false);
  const [selectedAddonToAdd, setSelectedAddonToAdd] = useState("");
  const [draftBindings, setDraftBindings] = useState<readonly ProductAddonBindingResponse[] | null>(
    null,
  );
  const [saving, setSaving] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);

  const disabled = readOnly || isArchived;

  const productAddonsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "addons"] as const,
    queryFn: ({ signal }) => getProductAddons(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const definitionsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "addons", "list", "ALL"] as const,
    queryFn: ({ signal }) => listCatalogAddons(apiClient, { limit: 100 }, signal),
    enabled: Boolean(tenantId),
  });

  const variantsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "variants"] as const,
    queryFn: ({ signal }) => listProductVariants(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const serverBindings = useMemo(
    () =>
      [...(productAddonsQuery.data?.bindings ?? [])].sort(
        (a, b) => (a.position ?? 0) - (b.position ?? 0),
      ),
    [productAddonsQuery.data?.bindings],
  );
  const bindings = draftBindings ?? serverBindings;

  const definitions = useMemo(
    () => definitionsQuery.data?.items ?? [],
    [definitionsQuery.data?.items],
  );
  const definitionsById = useMemo(() => {
    const map = new Map<string, AddonDefinitionResponse>();
    for (const def of definitions) {
      if (def.id) map.set(def.id, def);
    }
    return map;
  }, [definitions]);

  const variants = useMemo(() => variantsQuery.data?.items ?? [], [variantsQuery.data?.items]);
  const ownVariantIds = useMemo(
    () => new Set(variants.map((v) => v.id).filter((id): id is string => Boolean(id))),
    [variants],
  );

  const boundIds = useMemo(
    () => new Set(bindings.map((b) => b.addonId).filter((id): id is string => Boolean(id))),
    [bindings],
  );

  const availableToBind = useMemo(
    () =>
      definitions.filter(
        (def) =>
          def.id &&
          !boundIds.has(def.id) &&
          !(def.componentVariantId && ownVariantIds.has(def.componentVariantId)),
      ),
    [boundIds, definitions, ownVariantIds],
  );

  function commitDraft(next: readonly ProductAddonBindingResponse[]) {
    setDraftBindings(next);
    onDirtyChange?.(true);
    setFeedback(null);
  }

  function handleBindSelected() {
    if (disabled || !selectedAddonToAdd) return;
    if (bindings.length >= MAX_ADDONS_PER_PRODUCT) {
      setFeedback({
        tone: "warning",
        title: "Maximum bindings reached",
        message: `A product supports at most ${MAX_ADDONS_PER_PRODUCT} customization add-ons.`,
      });
      return;
    }
    const def = definitionsById.get(selectedAddonToAdd);
    if (!def || !def.id) return;
    if (boundIds.has(def.id)) {
      setFeedback({
        tone: "warning",
        title: "Already bound",
        message: `"${def.label}" is already attached to this product.`,
      });
      return;
    }
    const added: ProductAddonBindingResponse = {
      addonId: def.id,
      code: def.code,
      type: def.type,
      label: def.label,
      pricePaise: def.pricePaise,
      currency: def.currency,
      active: def.active,
      componentVariantId: def.componentVariantId,
      componentSku: def.componentSku,
      componentAvailable: def.type === "OPTION_COMPONENT" ? Boolean(def.active) : true,
      constraints: { required: false },
      position: bindings.length + 1,
    };
    setSelectedAddonToAdd("");
    commitDraft([...bindings, added]);
  }

  function handleRemove(addonId: string) {
    if (disabled) return;
    commitDraft(bindings.filter((b) => b.addonId !== addonId));
  }

  function handleMove(index: number, direction: -1 | 1) {
    if (disabled) return;
    const target = index + direction;
    if (target < 0 || target >= bindings.length) return;
    const next = [...bindings];
    const current = next[index]!;
    next[index] = next[target]!;
    next[target] = current;
    commitDraft(next);
  }

  function handleConstraintChange(addonId: string, patch: Partial<ProductAddonConstraintsDto>) {
    if (disabled) return;
    commitDraft(
      bindings.map((b) => {
        if (b.addonId !== addonId) return b;
        return {
          ...b,
          constraints: {
            ...b.constraints,
            ...patch,
          },
        };
      }),
    );
  }

  async function handleSaveBindings() {
    if (disabled || saving || draftBindings === null) return;

    for (const binding of draftBindings) {
      const def = binding.addonId ? definitionsById.get(binding.addonId) : undefined;
      if (def) {
        const err = validateBindingConstraintOverrides(def, binding.constraints ?? {});
        if (err) {
          setFeedback({
            tone: "danger",
            title: "Invalid constraint override",
            message: err,
          });
          return;
        }
      }
    }

    const expectedVersion = productAddonsQuery.data?.productVersion ?? productVersion;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);

    try {
      const updated = await replaceProductAddons(apiClient, productId, expectedVersion, {
        bindings: draftBindings
          .filter((b) => Boolean(b.addonId))
          .map((b) => ({
            addonId: b.addonId!,
            constraints: cleanConstraints(b.constraints ?? {}),
          })),
      });
      if (!isScopeCurrent(scope)) return;
      setDraftBindings(null);
      onDirtyChange?.(false);
      if (typeof updated.productVersion === "number") {
        onProductVersionChange(updated.productVersion);
      }
      await queryClient.invalidateQueries({
        queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "addons"],
      });
      const savedCount = updated.bindings?.length ?? draftBindings.length;
      setFeedback({
        tone: "success",
        title: "Customization bindings saved",
        message: `Saved ${savedCount} ordered add-on binding${savedCount === 1 ? "" : "s"} (product v${updated.productVersion ?? expectedVersion + 1}).`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED") {
        setFeedback({
          tone: "warning",
          title: "Product was updated elsewhere",
          message:
            "This product changed since you loaded add-ons. Reload the latest version before saving again.",
          showReload: true,
        });
        return;
      }
      setFeedback({
        tone: "danger",
        title: "Unable to save add-on bindings",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  return (
    <div className="space-y-6">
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
                  setDraftBindings(null);
                  onDirtyChange?.(false);
                  void productAddonsQuery.refetch();
                }}
              >
                Reload latest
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

      <SurfaceCard
        title="Product customization add-ons"
        description={`Bind up to ${MAX_ADDONS_PER_PRODUCT} reusable TEXT, NUMBER, or stock-backed OPTION_COMPONENT definitions in display order. Choice options are modeled as separate workspace add-on definitions so each ID stays stable for historical orders.`}
        headerAction={
          <Button variant="outline" size="sm" onClick={() => setDefDialogOpen(true)}>
            Manage add-on definitions
          </Button>
        }
      >
        {productAddonsQuery.isLoading || definitionsQuery.isLoading ? (
          <div className="space-y-3" aria-busy="true">
            <Skeleton className="h-16 w-full" />
            <Skeleton className="h-16 w-full" />
          </div>
        ) : productAddonsQuery.isError || definitionsQuery.isError ? (
          <ErrorState
            title="Unable to load customization add-ons"
            description={getMerchantErrorMessage(
              productAddonsQuery.error ?? definitionsQuery.error,
            )}
            action={
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  void productAddonsQuery.refetch();
                  void definitionsQuery.refetch();
                }}
              >
                Retry
              </Button>
            }
          />
        ) : (
          <div className="space-y-5">
            {!disabled ? (
              <div className="space-y-1.5 rounded-[8px] border border-border bg-surface-subtle/50 p-3">
                <div className="flex flex-wrap items-end gap-2">
                  <div className="min-w-[220px] flex-1">
                    <Field label="Bind existing add-on definition">
                      <Select
                        value={selectedAddonToAdd}
                        onChange={(e) => setSelectedAddonToAdd(e.target.value)}
                        disabled={saving || availableToBind.length === 0}
                      >
                        <option value="">
                          {availableToBind.length === 0
                            ? "No additional definitions available"
                            : "Select an add-on definition…"}
                        </option>
                        {availableToBind.map((def) => (
                          <option key={def.id} value={def.id}>
                            {def.label} ({formatAddonTypeLabel(def.type)} ·{" "}
                            {typeof def.pricePaise === "number"
                              ? formatMinorInr(def.pricePaise)
                              : "₹0.00"}
                            {def.active ? "" : " · Inactive"})
                          </option>
                        ))}
                      </Select>
                    </Field>
                  </div>
                  <Button
                    variant="outline"
                    size="md"
                    disabled={!selectedAddonToAdd || saving}
                    onClick={handleBindSelected}
                  >
                    <Plus className="h-4 w-4" aria-hidden="true" />
                    Bind add-on
                  </Button>
                </div>
                <p className="text-xs text-ink-muted">
                  Definitions referencing this product&apos;s own variants are excluded
                  (self-component guard).
                </p>
              </div>
            ) : null}

            {bindings.length === 0 ? (
              <EmptyState
                title="No customization add-ons bound"
                description="This product currently sells without personalization add-ons."
              />
            ) : (
              <div className="space-y-3">
                {bindings.map((binding, idx) => {
                  const addonId = binding.addonId ?? "";
                  const def = definitionsById.get(addonId);
                  const constraints = binding.constraints ?? {};
                  const allowedClasses = getAllowedCharacterClassOverrides(
                    def?.validationSchema?.characterClass,
                  );
                  const baseMinG = def?.validationSchema?.minGraphemes ?? 1;
                  const baseMaxG = def?.validationSchema?.maxGraphemes ?? MAX_ADDON_TEXT_GRAPHEMES;
                  const baseMinD = def?.validationSchema?.minDigits ?? 1;
                  const baseMaxD = def?.validationSchema?.maxDigits ?? 2;

                  return (
                    <div
                      key={addonId}
                      className="space-y-3 rounded-[8px] border border-border bg-surface p-4"
                    >
                      <div className="flex flex-wrap items-start justify-between gap-3">
                        <div className="min-w-0 space-y-1">
                          <div className="flex flex-wrap items-center gap-2">
                            <span className="text-xs font-mono text-ink-muted">#{idx + 1}</span>
                            <span className="font-semibold text-ink">{binding.label}</span>
                            <Badge tone="neutral">{formatAddonTypeLabel(binding.type)}</Badge>
                            <Badge tone={constraints.required ? "warning" : "neutral"}>
                              {constraints.required ? "Mandatory" : "Optional"}
                            </Badge>
                            <Badge tone={binding.active ? "success" : "warning"}>
                              {binding.active ? "Active" : "Inactive"}
                            </Badge>
                            {binding.type === "OPTION_COMPONENT" && !binding.componentAvailable ? (
                              <Badge tone="danger">Component unavailable</Badge>
                            ) : null}
                          </div>
                          <p className="font-mono text-xs text-ink-muted">
                            {binding.code} ·{" "}
                            {typeof binding.pricePaise === "number" && binding.pricePaise > 0
                              ? formatMinorInr(binding.pricePaise)
                              : "Free (₹0.00)"}
                            {binding.componentSku ? ` · SKU: ${binding.componentSku}` : ""}
                          </p>
                        </div>

                        {!disabled ? (
                          <div className="flex items-center gap-1">
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-label={`Move ${binding.label} up`}
                              disabled={idx === 0 || saving}
                              onClick={() => handleMove(idx, -1)}
                            >
                              <ArrowUp className="h-4 w-4" aria-hidden="true" />
                            </Button>
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-label={`Move ${binding.label} down`}
                              disabled={idx === bindings.length - 1 || saving}
                              onClick={() => handleMove(idx, 1)}
                            >
                              <ArrowDown className="h-4 w-4" aria-hidden="true" />
                            </Button>
                            <Button
                              variant="ghost"
                              size="sm"
                              aria-label={`Unbind ${binding.label}`}
                              disabled={saving}
                              onClick={() => handleRemove(addonId)}
                            >
                              <Trash2 className="h-4 w-4 text-danger" aria-hidden="true" />
                            </Button>
                          </div>
                        ) : null}
                      </div>

                      <div className="grid gap-3 border-t border-border pt-3 sm:grid-cols-3">
                        <div className="flex items-center">
                          <Checkbox
                            checked={Boolean(constraints.required)}
                            disabled={disabled || saving}
                            onChange={(e) =>
                              handleConstraintChange(addonId, { required: e.target.checked })
                            }
                            label="Required on product"
                            description="Mandatory add-ons must be active to publish."
                          />
                        </div>

                        {binding.type === "TEXT" ? (
                          <>
                            <Field
                              label={`Max graphemes (${baseMinG}–${baseMaxG})`}
                              description="Narrow only; blank uses definition default."
                            >
                              <Input
                                type="number"
                                min={baseMinG}
                                max={baseMaxG}
                                value={
                                  constraints.maxGraphemesOverride !== undefined
                                    ? String(constraints.maxGraphemesOverride)
                                    : ""
                                }
                                disabled={disabled || saving}
                                onChange={(e) => {
                                  const raw = e.target.value.trim();
                                  handleConstraintChange(addonId, {
                                    maxGraphemesOverride: raw
                                      ? Number.parseInt(raw, 10)
                                      : undefined,
                                  });
                                }}
                                placeholder={`Default (${baseMaxG})`}
                              />
                            </Field>
                            <Field
                              label="Character policy override"
                              description="May only equal or narrow definition policy."
                            >
                              <Select
                                value={constraints.characterClassOverride ?? ""}
                                disabled={disabled || saving}
                                onChange={(e) =>
                                  handleConstraintChange(addonId, {
                                    characterClassOverride: (e.target.value || undefined) as
                                      | AddonTextCharacterClass
                                      | undefined,
                                  })
                                }
                              >
                                <option value="">Use definition default</option>
                                {allowedClasses.map((opt) => (
                                  <option key={opt.value} value={opt.value}>
                                    {opt.label}
                                  </option>
                                ))}
                              </Select>
                            </Field>
                          </>
                        ) : null}

                        {binding.type === "NUMBER" ? (
                          <>
                            <Field label={`Min digits (${baseMinD}–${baseMaxD})`}>
                              <Select
                                value={
                                  constraints.minDigitsOverride !== undefined
                                    ? String(constraints.minDigitsOverride)
                                    : ""
                                }
                                disabled={disabled || saving}
                                onChange={(e) => {
                                  const raw = e.target.value;
                                  handleConstraintChange(addonId, {
                                    minDigitsOverride: raw ? Number.parseInt(raw, 10) : undefined,
                                  });
                                }}
                              >
                                <option value="">Default ({baseMinD})</option>
                                <option value="1">1 digit</option>
                                <option value="2">2 digits</option>
                              </Select>
                            </Field>
                            <Field label={`Max digits (${baseMinD}–${baseMaxD})`}>
                              <Select
                                value={
                                  constraints.maxDigitsOverride !== undefined
                                    ? String(constraints.maxDigitsOverride)
                                    : ""
                                }
                                disabled={disabled || saving}
                                onChange={(e) => {
                                  const raw = e.target.value;
                                  handleConstraintChange(addonId, {
                                    maxDigitsOverride: raw ? Number.parseInt(raw, 10) : undefined,
                                  });
                                }}
                              >
                                <option value="">Default ({baseMaxD})</option>
                                <option value="1">1 digit</option>
                                <option value="2">2 digits</option>
                              </Select>
                            </Field>
                          </>
                        ) : null}

                        {binding.type === "OPTION_COMPONENT" ? (
                          <div className="sm:col-span-2 flex items-center text-xs text-ink-muted">
                            Component option availability is linked to SKU{" "}
                            <code className="mx-1 font-mono">{binding.componentSku ?? "—"}</code>.
                            Inventory reservation and stock adjustments belong to Phase 9C.
                          </div>
                        ) : null}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}

            {!disabled ? (
              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-4">
                <span className="text-xs text-ink-muted">
                  {bindings.length} / {MAX_ADDONS_PER_PRODUCT} add-ons bound
                  {draftBindings !== null ? " · Unsaved changes" : ""}
                </span>
                <div className="flex flex-wrap items-center gap-2">
                  <Button
                    variant="outline"
                    size="sm"
                    disabled={saving || draftBindings === null}
                    onClick={() => {
                      setDraftBindings(null);
                      onDirtyChange?.(false);
                      setFeedback(null);
                    }}
                  >
                    Discard changes
                  </Button>
                  <Button
                    variant="primary"
                    size="sm"
                    loading={saving}
                    disabled={draftBindings === null}
                    onClick={() => void handleSaveBindings()}
                  >
                    Save bindings
                  </Button>
                </div>
              </div>
            ) : null}
          </div>
        )}
      </SurfaceCard>

      <ProductCustomizationPreview
        bindings={bindings}
        definitionsById={definitionsById}
        variants={variants}
      />

      <AddonDefinitionDialog
        open={defDialogOpen}
        onClose={() => setDefDialogOpen(false)}
        tenantId={tenantId}
        currentProductId={productId}
        readOnly={readOnly}
      />
    </div>
  );
}
