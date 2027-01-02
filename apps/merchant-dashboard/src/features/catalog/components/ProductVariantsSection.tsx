import { type FormEvent, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import type {
  PackageDimensionsDto,
  VariantOptionSelectionRequest,
  VariantResponse,
} from "@commerceos/api-client";

type DimensionUnit = NonNullable<PackageDimensionsDto["unit"]>;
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
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { DataTableContainer, DataTableHeaderCell } from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  createProductVariant,
  listCatalogAttributes,
  listProductVariants,
  updateProductVariant,
} from "../api/catalog-api";
import { formatMinorInr, formatPaiseToInput, parseInrToPaise } from "../validation/catalog-money";
import {
  buildVariantMatrix,
  computeOptionSignature,
  isValidSku,
} from "../validation/catalog-validation";
import { AttributeManagerDialog } from "./AttributeManagerDialog";

const DIMENSION_UNITS: readonly DimensionUnit[] = ["CM", "MM", "IN"];

export interface ProductVariantsSectionProps {
  readonly tenantId: string;
  readonly productId: string;
  readonly productSlug: string;
  readonly isArchived: boolean;
  readonly readOnly: boolean;
}

interface MatrixOutcome {
  readonly created: number;
  readonly skippedExisting: number;
  readonly failed: readonly { readonly sku: string; readonly reason: string }[];
  readonly stoppedForEntitlement: boolean;
}

export function ProductVariantsSection({
  tenantId,
  productId,
  productSlug,
  isArchived,
  readOnly,
}: ProductVariantsSectionProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [attrManagerOpen, setAttrManagerOpen] = useState(false);
  const [editorOpen, setEditorOpen] = useState(false);
  const [editingVariant, setEditingVariant] = useState<VariantResponse | null>(null);
  const [matrixOpen, setMatrixOpen] = useState(false);

  // Single variant form state
  const [sku, setSku] = useState("");
  const [priceInr, setPriceInr] = useState("");
  const [compareAtInr, setCompareAtInr] = useState("");
  const [weightG, setWeightG] = useState("250");
  const [dimUnit, setDimUnit] = useState<DimensionUnit>("CM");
  const [dimL, setDimL] = useState("");
  const [dimW, setDimW] = useState("");
  const [dimH, setDimH] = useState("");
  const [active, setActive] = useState(true);
  const [selectedOptions, setSelectedOptions] = useState<Record<string, string>>({});
  const [formError, setFormError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  // Matrix generator state
  const [matrixSelection, setMatrixSelection] = useState<Record<string, string[]>>({});
  const [matrixSkuPrefix, setMatrixSkuPrefix] = useState(productSlug.toUpperCase().slice(0, 24));
  const [matrixPriceInr, setMatrixPriceInr] = useState("999.00");
  const [matrixWeightG, setMatrixWeightG] = useState("250");
  const [matrixRunning, setMatrixRunning] = useState(false);
  const [matrixOutcome, setMatrixOutcome] = useState<MatrixOutcome | null>(null);

  const [sectionFeedback, setSectionFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const disabled = readOnly || isArchived;

  const variantsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "variants"] as const,
    queryFn: ({ signal }) => listProductVariants(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const axesQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "attributes", "variantAxes"] as const,
    queryFn: ({ signal }) =>
      listCatalogAttributes(apiClient, { variantAxis: true, limit: 100 }, signal),
    enabled: Boolean(tenantId),
  });

  const variants = useMemo(() => variantsQuery.data?.items ?? [], [variantsQuery.data?.items]);
  const axes = useMemo(() => axesQuery.data?.items ?? [], [axesQuery.data?.items]);
  const existingSignatures = useMemo(
    () => new Set(variants.map((v) => v.optionSignature ?? "")),
    [variants],
  );

  const matrixPreview = useMemo(() => {
    const chosenAxes = axes
      .filter((attr) => attr.id && (matrixSelection[attr.id]?.length ?? 0) > 0)
      .map((attr) => ({
        attribute: attr,
        values: (attr.values ?? []).filter(
          (val) => val.id && matrixSelection[attr.id!]!.includes(val.id),
        ),
      }));
    return buildVariantMatrix(chosenAxes, matrixSkuPrefix);
  }, [axes, matrixSelection, matrixSkuPrefix]);

  function openCreateModal() {
    setEditingVariant(null);
    setSku("");
    setPriceInr("");
    setCompareAtInr("");
    setWeightG("250");
    setDimUnit("CM");
    setDimL("");
    setDimW("");
    setDimH("");
    setActive(true);
    setSelectedOptions({});
    setFormError(null);
    setEditorOpen(true);
  }

  function openEditModal(variant: VariantResponse) {
    setEditingVariant(variant);
    setSku(variant.sku ?? "");
    setPriceInr(
      typeof variant.pricePaise === "number" ? formatPaiseToInput(variant.pricePaise) : "",
    );
    setCompareAtInr(
      typeof variant.compareAtPaise === "number" ? formatPaiseToInput(variant.compareAtPaise) : "",
    );
    setWeightG(String(variant.weightG ?? 250));
    setDimUnit(variant.dimensions?.unit ?? "CM");
    setDimL(variant.dimensions?.length !== undefined ? String(variant.dimensions.length) : "");
    setDimW(variant.dimensions?.width !== undefined ? String(variant.dimensions.width) : "");
    setDimH(variant.dimensions?.height !== undefined ? String(variant.dimensions.height) : "");
    setActive(Boolean(variant.active));
    const opts: Record<string, string> = {};
    for (const opt of variant.options ?? []) {
      if (opt.attributeId && opt.attributeValueId) {
        opts[opt.attributeId] = opt.attributeValueId;
      }
    }
    setSelectedOptions(opts);
    setFormError(null);
    setEditorOpen(true);
  }

  async function refreshVariants() {
    await queryClient.invalidateQueries({
      queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "variants"],
    });
  }

  async function handleSaveVariant(event: FormEvent) {
    event.preventDefault();
    if (disabled || saving) return;

    if (!isValidSku(sku)) {
      setFormError(
        "SKU must be 2–64 characters using uppercase letters, digits, '.', '-', or '_'.",
      );
      return;
    }
    const parsedPrice = parseInrToPaise(priceInr, { allowZero: true });
    if (!parsedPrice.ok) {
      setFormError(`Selling price: ${parsedPrice.error}`);
      return;
    }
    let compareAtPaise: number | undefined;
    if (compareAtInr.trim()) {
      const parsedCompare = parseInrToPaise(compareAtInr, { allowZero: true });
      if (!parsedCompare.ok) {
        setFormError(`Compare-at price: ${parsedCompare.error}`);
        return;
      }
      if (parsedCompare.paise < parsedPrice.paise) {
        setFormError("Compare-at price must be greater than or equal to selling price.");
        return;
      }
      compareAtPaise = parsedCompare.paise;
    }
    const parsedWeight = Number.parseInt(weightG, 10);
    if (!Number.isInteger(parsedWeight) || parsedWeight < 1 || parsedWeight > 1_000_000) {
      setFormError("Weight must be an integer between 1 and 1,000,000 grams.");
      return;
    }

    const hasAnyDim = Boolean(dimL.trim() || dimW.trim() || dimH.trim());
    let dimensions:
      | { unit: DimensionUnit; length: number; width: number; height: number }
      | undefined;
    if (hasAnyDim) {
      const l = Number(dimL);
      const w = Number(dimW);
      const h = Number(dimH);
      if (
        !Number.isFinite(l) ||
        l <= 0 ||
        !Number.isFinite(w) ||
        w <= 0 ||
        !Number.isFinite(h) ||
        h <= 0
      ) {
        setFormError("Provide positive length, width, and height, or leave all three blank.");
        return;
      }
      dimensions = { unit: dimUnit, length: l, width: w, height: h };
    }

    const optionPairs: VariantOptionSelectionRequest[] = Object.entries(selectedOptions)
      .filter(([, valueId]) => Boolean(valueId))
      .map(([attributeId, attributeValueId]) => ({ attributeId, attributeValueId }));

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFormError(null);
    setSectionFeedback(null);

    try {
      if (editingVariant?.id && typeof editingVariant.version === "number") {
        await updateProductVariant(
          apiClient,
          productId,
          editingVariant.id,
          editingVariant.version,
          {
            sku: sku.trim().toUpperCase(),
            pricePaise: parsedPrice.paise,
            ...(compareAtPaise !== undefined
              ? { compareAtPaise }
              : editingVariant.compareAtPaise != null
                ? { clearCompareAtPrice: true }
                : {}),
            currency: "INR",
            weightG: parsedWeight,
            ...(dimensions
              ? { dimensions }
              : editingVariant.dimensions
                ? { clearDimensions: true }
                : {}),
            options: optionPairs,
            active,
          },
        );
        if (!isScopeCurrent(scope)) return;
        setEditorOpen(false);
        setSectionFeedback({
          tone: "success",
          title: "Variant updated",
          message: `Saved changes to SKU ${sku.trim().toUpperCase()}.`,
        });
      } else {
        await createProductVariant(apiClient, productId, {
          sku: sku.trim().toUpperCase(),
          pricePaise: parsedPrice.paise,
          ...(compareAtPaise !== undefined ? { compareAtPaise } : {}),
          currency: "INR",
          weightG: parsedWeight,
          ...(dimensions ? { dimensions } : {}),
          options: optionPairs,
          active,
        });
        if (!isScopeCurrent(scope)) return;
        setEditorOpen(false);
        setSectionFeedback({
          tone: "success",
          title: "Variant created",
          message: `Created SKU ${sku.trim().toUpperCase()}.`,
        });
      }
      await refreshVariants();
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (
        isMerchantApiError(err) &&
        (err.code === "TENANT_RESTRICTED" ||
          err.code === "PLAN_LIMIT_REACHED" ||
          ((err.status === 403 || err.status === 409) &&
            (err.detail.toLowerCase().includes("entitlement") ||
              err.detail.toLowerCase().includes("limit") ||
              err.detail.toLowerCase().includes("restricted"))))
      ) {
        setFormError(
          getMerchantErrorMessage(err) ||
            "Creating new SKUs is blocked by your plan SKU quota (max_skus) or restricted workspace status. Existing variants can still be updated.",
        );
      } else if (isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED") {
        setFormError("This variant changed elsewhere. Close this dialog, reload, and retry.");
      } else {
        setFormError(getMerchantErrorMessage(err));
      }
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handleRunMatrix() {
    if (disabled || matrixRunning) return;
    const parsedPrice = parseInrToPaise(matrixPriceInr, { allowZero: true });
    if (!parsedPrice.ok) {
      setSectionFeedback({
        tone: "danger",
        title: "Invalid default price",
        message: parsedPrice.error,
      });
      return;
    }
    const parsedWeight = Number.parseInt(matrixWeightG, 10);
    if (!Number.isInteger(parsedWeight) || parsedWeight < 1 || parsedWeight > 1_000_000) {
      setSectionFeedback({
        tone: "danger",
        title: "Invalid default weight",
        message: "Weight must be an integer between 1 and 1,000,000 grams.",
      });
      return;
    }

    const toCreate = matrixPreview.candidates.filter((c) => !existingSignatures.has(c.signature));
    const skippedExisting = matrixPreview.candidates.length - toCreate.length;
    if (toCreate.length === 0) {
      setMatrixOutcome({
        created: 0,
        skippedExisting,
        failed: [],
        stoppedForEntitlement: false,
      });
      return;
    }

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setMatrixRunning(true);
    setMatrixOutcome(null);
    let created = 0;
    let stoppedForEntitlement = false;
    const failed: { sku: string; reason: string }[] = [];

    try {
      for (const candidate of toCreate) {
        if (!isScopeCurrent(scope)) return;
        try {
          await createProductVariant(apiClient, productId, {
            sku: candidate.skuSuggestion,
            pricePaise: parsedPrice.paise,
            currency: "INR",
            weightG: parsedWeight,
            options: [...candidate.options],
            active: true,
          });
          created += 1;
        } catch (err) {
          const isEntitlement =
            isMerchantApiError(err) &&
            (err.code === "TENANT_RESTRICTED" ||
              err.code === "PLAN_LIMIT_REACHED" ||
              ((err.status === 403 || err.status === 409) &&
                (err.detail.toLowerCase().includes("entitlement") ||
                  err.detail.toLowerCase().includes("limit") ||
                  err.detail.toLowerCase().includes("restricted"))));
          failed.push({
            sku: candidate.skuSuggestion,
            reason: isEntitlement
              ? getMerchantErrorMessage(err) || "Blocked by plan SKU quota or restricted mode."
              : getMerchantErrorMessage(err),
          });
          if (isEntitlement) {
            stoppedForEntitlement = true;
            break;
          }
        }
      }
      if (!isScopeCurrent(scope)) return;
      setMatrixOutcome({ created, skippedExisting, failed, stoppedForEntitlement });
      if (created > 0) {
        await refreshVariants();
      }
    } finally {
      release();
      setMatrixRunning(false);
    }
  }

  return (
    <div className="space-y-5">
      {sectionFeedback ? (
        <Alert
          tone={sectionFeedback.tone}
          title={sectionFeedback.title}
          action={
            <Button variant="ghost" size="sm" onClick={() => setSectionFeedback(null)}>
              Dismiss
            </Button>
          }
        >
          {sectionFeedback.message}
        </Alert>
      ) : null}

      <SurfaceCard
        title="SKU variants"
        description="Manage individual sellable SKUs, exact integer-paise INR pricing, shipping weights, and option combinations. Existing variants cannot be deleted; deactivate unused SKUs instead."
        headerAction={
          <div className="flex flex-wrap items-center gap-2">
            <Button variant="outline" size="sm" onClick={() => setAttrManagerOpen(true)}>
              Manage variant axes
            </Button>
            {!disabled ? (
              <>
                <Button
                  variant="outline"
                  size="sm"
                  onClick={() => {
                    setMatrixOutcome(null);
                    setMatrixOpen(true);
                  }}
                >
                  Generate matrix
                </Button>
                <Button variant="primary" size="sm" onClick={openCreateModal}>
                  Add variant
                </Button>
              </>
            ) : null}
          </div>
        }
      >
        {variantsQuery.isLoading ? (
          <Skeleton className="h-24 w-full" />
        ) : variantsQuery.isError ? (
          <ErrorState
            title="Unable to load variants"
            description={getMerchantErrorMessage(variantsQuery.error)}
            action={
              <Button variant="outline" size="sm" onClick={() => void variantsQuery.refetch()}>
                Retry
              </Button>
            }
          />
        ) : variants.length === 0 ? (
          <EmptyState
            title="No SKU variants yet"
            description="Products need at least one active variant with valid price and positive weight before publication."
          />
        ) : (
          <DataTableContainer caption="Product SKU variants">
            <thead>
              <tr>
                <DataTableHeaderCell>SKU</DataTableHeaderCell>
                <DataTableHeaderCell>Options</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Price</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Compare-at</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Weight</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
              </tr>
            </thead>
            <tbody>
              {variants.map((variant) => (
                <tr key={variant.id} className="border-b border-border last:border-b-0">
                  <td className="whitespace-nowrap px-4 py-3 font-mono text-xs font-medium text-ink">
                    {variant.sku}
                    <span className="ml-1.5 text-[11px] text-ink-muted">v{variant.version}</span>
                  </td>
                  <td className="px-4 py-3 text-xs text-ink-muted">
                    {(variant.options ?? []).length > 0
                      ? (variant.options ?? [])
                          .map((o) => `${o.attributeLabel}: ${o.valueLabel}`)
                          .join(" · ")
                      : "Default (single variant)"}
                  </td>
                  <td className="cos-tabular whitespace-nowrap px-4 py-3 text-right text-sm font-medium text-ink">
                    {typeof variant.pricePaise === "number"
                      ? formatMinorInr(variant.pricePaise)
                      : "—"}
                  </td>
                  <td className="cos-tabular whitespace-nowrap px-4 py-3 text-right text-xs text-ink-muted">
                    {typeof variant.compareAtPaise === "number"
                      ? formatMinorInr(variant.compareAtPaise)
                      : "—"}
                  </td>
                  <td className="cos-tabular whitespace-nowrap px-4 py-3 text-right text-xs text-ink">
                    {variant.weightG} g
                  </td>
                  <td className="whitespace-nowrap px-4 py-3">
                    <Badge tone={variant.active ? "success" : "neutral"}>
                      {variant.active ? "Active" : "Inactive"}
                    </Badge>
                  </td>
                  <td className="whitespace-nowrap px-4 py-3 text-right">
                    <div className="inline-flex flex-wrap items-center justify-end gap-2">
                      <PermissionGate anyOf={["INVENTORY_MANAGE", "INVENTORY_FULFILMENT_ADJUST"]}>
                        {variant.id ? (
                          <Button asChild variant="ghost" size="sm">
                            <Link to={`/inventory?variantId=${encodeURIComponent(variant.id)}`}>
                              Inventory
                            </Link>
                          </Button>
                        ) : null}
                      </PermissionGate>
                      {!disabled ? (
                        <Button variant="outline" size="sm" onClick={() => openEditModal(variant)}>
                          Edit
                        </Button>
                      ) : null}
                    </div>
                  </td>
                </tr>
              ))}
            </tbody>
          </DataTableContainer>
        )}
      </SurfaceCard>

      {/* Single variant create / edit dialog */}
      <Dialog
        open={editorOpen}
        onClose={() => {
          if (!saving) setEditorOpen(false);
        }}
        title={editingVariant ? `Edit variant ${editingVariant.sku}` : "Add SKU variant"}
        description="Selling prices accept INR decimals and convert cleanly to exact integer paise before calling the API."
        className="max-w-xl"
        footer={
          <>
            <Button variant="outline" disabled={saving} onClick={() => setEditorOpen(false)}>
              Cancel
            </Button>
            <Button type="submit" form="variant-editor-form" variant="primary" loading={saving}>
              {editingVariant ? "Save variant" : "Create variant"}
            </Button>
          </>
        }
      >
        <form
          id="variant-editor-form"
          onSubmit={(e) => void handleSaveVariant(e)}
          className="space-y-4"
          noValidate
        >
          {formError ? (
            <Alert tone="danger" title="Cannot save variant">
              {formError}
            </Alert>
          ) : null}

          <div className="grid gap-3 sm:grid-cols-2">
            <Field label="SKU" required>
              <Input
                value={sku}
                maxLength={64}
                disabled={saving}
                onChange={(e) => setSku(e.target.value.toUpperCase())}
                placeholder="e.g., KR-JRS-BLK-M"
              />
            </Field>
            <Field label="Weight (grams)" required>
              <Input
                type="number"
                min={1}
                max={1_000_000}
                value={weightG}
                disabled={saving}
                onChange={(e) => setWeightG(e.target.value)}
              />
            </Field>
            <Field label="Selling price (INR)" required>
              <Input
                value={priceInr}
                inputMode="decimal"
                disabled={saving}
                onChange={(e) => setPriceInr(e.target.value)}
                placeholder="e.g., 1499.50"
              />
            </Field>
            <Field label="Compare-at price (INR)" description="Optional; must be >= selling price.">
              <Input
                value={compareAtInr}
                inputMode="decimal"
                disabled={saving}
                onChange={(e) => setCompareAtInr(e.target.value)}
                placeholder="e.g., 1899.00"
              />
            </Field>
          </div>

          <div className="space-y-2 rounded-[6px] border border-border p-3">
            <p className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
              Parcel dimensions (optional)
            </p>
            <div className="grid gap-2 sm:grid-cols-4">
              <Field label="Unit">
                <Select
                  value={dimUnit}
                  disabled={saving}
                  onChange={(e) => setDimUnit(e.target.value as DimensionUnit)}
                >
                  {DIMENSION_UNITS.map((u) => (
                    <option key={u} value={u}>
                      {u}
                    </option>
                  ))}
                </Select>
              </Field>
              <Field label="Length">
                <Input
                  inputMode="decimal"
                  value={dimL}
                  disabled={saving}
                  onChange={(e) => setDimL(e.target.value)}
                />
              </Field>
              <Field label="Width">
                <Input
                  inputMode="decimal"
                  value={dimW}
                  disabled={saving}
                  onChange={(e) => setDimW(e.target.value)}
                />
              </Field>
              <Field label="Height">
                <Input
                  inputMode="decimal"
                  value={dimH}
                  disabled={saving}
                  onChange={(e) => setDimH(e.target.value)}
                />
              </Field>
            </div>
          </div>

          {axes.length > 0 ? (
            <div className="space-y-2">
              <p className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                Option axes
              </p>
              <div className="grid gap-3 sm:grid-cols-2">
                {axes.map((attr) => {
                  const attrId = attr.id ?? "";
                  return (
                    <Field key={attrId} label={attr.label ?? attr.code ?? "Option"}>
                      <Select
                        value={selectedOptions[attrId] ?? ""}
                        disabled={saving}
                        onChange={(e) =>
                          setSelectedOptions((prev) => ({ ...prev, [attrId]: e.target.value }))
                        }
                      >
                        <option value="">Not assigned</option>
                        {(attr.values ?? []).map((val) => (
                          <option key={val.id} value={val.id}>
                            {val.label} ({val.code})
                          </option>
                        ))}
                      </Select>
                    </Field>
                  );
                })}
              </div>
              <p className="text-xs text-ink-muted">
                Canonical option signature:{" "}
                <code className="font-mono">
                  {computeOptionSignature(
                    Object.entries(selectedOptions)
                      .filter(([, v]) => Boolean(v))
                      .map(([attributeId, attributeValueId]) => ({
                        attributeId,
                        attributeValueId,
                      })),
                  )}
                </code>
              </p>
            </div>
          ) : null}

          <Checkbox
            checked={active}
            disabled={saving}
            onChange={(e) => setActive(e.target.checked)}
            label="Active variant"
            description="Published products must retain at least one active variant."
          />
        </form>
      </Dialog>

      {/* Variant matrix generator dialog */}
      <Dialog
        open={matrixOpen}
        onClose={() => {
          if (!matrixRunning) setMatrixOpen(false);
        }}
        title="Generate variant matrix"
        description="Creates missing SKU combinations individually via POST /variants. Because there is no bulk endpoint, any partial successes remain saved and are reported explicitly."
        className="max-w-2xl"
        footer={
          <>
            <Button variant="outline" disabled={matrixRunning} onClick={() => setMatrixOpen(false)}>
              Close
            </Button>
            <Button
              variant="primary"
              loading={matrixRunning}
              disabled={matrixPreview.candidates.length === 0}
              onClick={() => void handleRunMatrix()}
            >
              Create missing combinations
            </Button>
          </>
        }
      >
        <div className="space-y-4">
          {matrixOutcome ? (
            <Alert
              tone={
                matrixOutcome.failed.length === 0
                  ? "success"
                  : matrixOutcome.created > 0
                    ? "warning"
                    : "danger"
              }
              title="Matrix run summary"
            >
              <p>
                Created: {matrixOutcome.created} · Skipped existing: {matrixOutcome.skippedExisting}{" "}
                · Failed: {matrixOutcome.failed.length}
                {matrixOutcome.stoppedForEntitlement
                  ? " (stopped early due to entitlement 403)"
                  : ""}
              </p>
              {matrixOutcome.failed.length > 0 ? (
                <ul className="mt-2 list-disc space-y-1 pl-5 text-xs">
                  {matrixOutcome.failed.map((f) => (
                    <li key={f.sku}>
                      <code className="font-mono">{f.sku}</code>: {f.reason}
                    </li>
                  ))}
                </ul>
              ) : null}
            </Alert>
          ) : null}

          <div className="grid gap-3 sm:grid-cols-3">
            <Field label="SKU prefix" required>
              <Input
                value={matrixSkuPrefix}
                disabled={matrixRunning}
                onChange={(e) => setMatrixSkuPrefix(e.target.value.toUpperCase())}
              />
            </Field>
            <Field label="Default price (INR)" required>
              <Input
                value={matrixPriceInr}
                inputMode="decimal"
                disabled={matrixRunning}
                onChange={(e) => setMatrixPriceInr(e.target.value)}
              />
            </Field>
            <Field label="Default weight (g)" required>
              <Input
                type="number"
                min={1}
                value={matrixWeightG}
                disabled={matrixRunning}
                onChange={(e) => setMatrixWeightG(e.target.value)}
              />
            </Field>
          </div>

          {axes.length === 0 ? (
            <EmptyState
              title="No variant axes defined"
              description="Open Manage variant axes to define generic axes (e.g., Size, Color, Finish, Capacity)."
            />
          ) : (
            <div className="space-y-3">
              {axes.map((attr) => {
                const attrId = attr.id ?? "";
                const chosen = new Set(matrixSelection[attrId] ?? []);
                return (
                  <div key={attrId} className="rounded-[6px] border border-border p-3">
                    <p className="mb-2 text-sm font-semibold text-ink">{attr.label}</p>
                    <div className="flex flex-wrap gap-3">
                      {(attr.values ?? []).map((val) => {
                        if (!val.id) return null;
                        return (
                          <Checkbox
                            key={val.id}
                            checked={chosen.has(val.id)}
                            disabled={matrixRunning}
                            onChange={() => {
                              const next = new Set(chosen);
                              if (next.has(val.id!)) next.delete(val.id!);
                              else next.add(val.id!);
                              setMatrixSelection((prev) => ({ ...prev, [attrId]: [...next] }));
                            }}
                            label={val.label}
                          />
                        );
                      })}
                    </div>
                  </div>
                );
              })}
            </div>
          )}

          {matrixPreview.truncated ? (
            <Alert tone="warning" title="Combination cap reached">
              Matrix preview is capped at 50 combinations per run. Narrow your selection to create
              additional variants in a second batch.
            </Alert>
          ) : null}

          {matrixPreview.candidates.length > 0 ? (
            <div className="max-h-52 overflow-y-auto rounded-[6px] border border-border">
              <div className="divide-y divide-border text-xs">
                {matrixPreview.candidates.map((cand) => {
                  const exists = existingSignatures.has(cand.signature);
                  return (
                    <div
                      key={cand.signature}
                      className="flex items-center justify-between gap-2 px-3 py-2"
                    >
                      <span className="min-w-0 truncate text-ink">{cand.label}</span>
                      <span className="flex shrink-0 items-center gap-2">
                        <code className="font-mono text-ink-muted">{cand.skuSuggestion}</code>
                        <Badge tone={exists ? "neutral" : "success"}>
                          {exists ? "Exists" : "New"}
                        </Badge>
                      </span>
                    </div>
                  );
                })}
              </div>
            </div>
          ) : null}
        </div>
      </Dialog>

      <AttributeManagerDialog
        open={attrManagerOpen}
        onClose={() => setAttrManagerOpen(false)}
        tenantId={tenantId}
        readOnly={readOnly}
      />
    </div>
  );
}
