import { useEffect, useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Alert, Badge, Button, Checkbox, EmptyState, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  getProductAttributes,
  getProductCategories,
  listCatalogAttributes,
  listCatalogCategories,
  replaceProductAttributes,
  replaceProductCategories,
} from "../api/catalog-api";
import { AttributeManagerDialog } from "./AttributeManagerDialog";
import { CategoryManagerDialog } from "./CategoryManagerDialog";

const MAX_CATEGORIES_PER_PRODUCT = 20;
const MAX_ATTRIBUTES_PER_PRODUCT = 50;

export interface ProductTaxonomyPanelProps {
  readonly tenantId: string;
  readonly productId: string;
  readonly productVersion: number;
  readonly isArchived: boolean;
  readonly readOnly: boolean;
  readonly onProductVersionChange: (nextVersion: number) => void;
  readonly onDirtyChange?: (dirty: boolean) => void;
}

export function ProductTaxonomyPanel({
  tenantId,
  productId,
  productVersion,
  isArchived,
  readOnly,
  onProductVersionChange,
  onDirtyChange,
}: ProductTaxonomyPanelProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();

  const [categoryDialogOpen, setCategoryDialogOpen] = useState(false);
  const [attributeDialogOpen, setAttributeDialogOpen] = useState(false);

  const [draftCategoryIds, setDraftCategoryIds] = useState<string[] | null>(null);
  const [draftAttrValueIds, setDraftAttrValueIds] = useState<string[] | null>(null);
  const [savingCats, setSavingCats] = useState(false);
  const [savingAttrs, setSavingAttrs] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "danger" | "warning";
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const disabled = readOnly || isArchived;

  const allCategoriesQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "categories", "list"] as const,
    queryFn: ({ signal }) => listCatalogCategories(apiClient, { limit: 100 }, signal),
    enabled: Boolean(tenantId),
  });

  const assignedCategoriesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).productDetail(productId),
      "categories",
    ] as const,
    queryFn: ({ signal }) => getProductCategories(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const allAttributesQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "attributes", "list"] as const,
    queryFn: ({ signal }) => listCatalogAttributes(apiClient, { limit: 100 }, signal),
    enabled: Boolean(tenantId),
  });

  const assignedAttributesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).productDetail(productId),
      "attributes",
    ] as const,
    queryFn: ({ signal }) => getProductAttributes(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });

  const serverCategoryIds = useMemo(
    () =>
      (assignedCategoriesQuery.data?.items ?? [])
        .map((c) => c.id)
        .filter((id): id is string => Boolean(id)),
    [assignedCategoriesQuery.data?.items],
  );
  const selectedCategoryIds = draftCategoryIds ?? serverCategoryIds;

  const serverAttrValueIds = useMemo(
    () =>
      (assignedAttributesQuery.data?.items ?? [])
        .map((a) => a.attributeValueId)
        .filter((id): id is string => Boolean(id)),
    [assignedAttributesQuery.data?.items],
  );
  const selectedAttrValueIds = draftAttrValueIds ?? serverAttrValueIds;

  const descriptiveAttributes = useMemo(
    () => (allAttributesQuery.data?.items ?? []).filter((a) => !a.variantAxis),
    [allAttributesQuery.data?.items],
  );

  const categoriesDirty = useMemo(() => {
    if (draftCategoryIds === null) return false;
    return [...draftCategoryIds].sort().join(",") !== [...serverCategoryIds].sort().join(",");
  }, [draftCategoryIds, serverCategoryIds]);

  const attributesDirty = useMemo(() => {
    if (draftAttrValueIds === null) return false;
    return [...draftAttrValueIds].sort().join(",") !== [...serverAttrValueIds].sort().join(",");
  }, [draftAttrValueIds, serverAttrValueIds]);

  useEffect(() => {
    onDirtyChange?.(categoriesDirty || attributesDirty);
  }, [attributesDirty, categoriesDirty, onDirtyChange]);

  useEffect(() => {
    return () => {
      onDirtyChange?.(false);
    };
  }, [onDirtyChange]);

  function toggleCategory(id: string) {
    const current = new Set(selectedCategoryIds);
    if (current.has(id)) {
      current.delete(id);
    } else if (current.size < MAX_CATEGORIES_PER_PRODUCT) {
      current.add(id);
    }
    setDraftCategoryIds([...current]);
  }

  function toggleAttributeValue(attrType: string | undefined, siblingIds: string[], id: string) {
    const current = new Set(selectedAttrValueIds);
    if (current.has(id)) {
      current.delete(id);
    } else {
      // Backend enforces single value for non-SELECT descriptive attributes
      if (attrType !== "SELECT") {
        for (const sib of siblingIds) {
          current.delete(sib);
        }
      }
      if (current.size < MAX_ATTRIBUTES_PER_PRODUCT) {
        current.add(id);
      }
    }
    setDraftAttrValueIds([...current]);
  }

  async function saveCategories() {
    if (disabled || savingCats) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSavingCats(true);
    setFeedback(null);
    const expectedVersion = assignedCategoriesQuery.data?.productVersion ?? productVersion;
    try {
      const updated = await replaceProductCategories(apiClient, productId, expectedVersion, {
        categoryIds: selectedCategoryIds,
      });
      if (!isScopeCurrent(scope)) return;
      setDraftCategoryIds(null);
      if (typeof updated.productVersion === "number") {
        onProductVersionChange(updated.productVersion);
      }
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).productDetail(productId),
      });
      setFeedback({
        tone: "success",
        title: "Categories saved",
        message: `Assigned ${selectedCategoryIds.length} categor${selectedCategoryIds.length === 1 ? "y" : "ies"} to this product.`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title:
          isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED"
            ? "Product changed elsewhere"
            : "Unable to save categories",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSavingCats(false);
    }
  }

  async function saveAttributes() {
    if (disabled || savingAttrs) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSavingAttrs(true);
    setFeedback(null);
    const expectedVersion = assignedAttributesQuery.data?.productVersion ?? productVersion;
    try {
      const updated = await replaceProductAttributes(apiClient, productId, expectedVersion, {
        attributeValueIds: selectedAttrValueIds,
      });
      if (!isScopeCurrent(scope)) return;
      setDraftAttrValueIds(null);
      if (typeof updated.productVersion === "number") {
        onProductVersionChange(updated.productVersion);
      }
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).productDetail(productId),
      });
      setFeedback({
        tone: "success",
        title: "Attributes saved",
        message: `Assigned ${selectedAttrValueIds.length} descriptive attribute value${selectedAttrValueIds.length === 1 ? "" : "s"}.`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title:
          isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED"
            ? "Product changed elsewhere"
            : "Unable to save attributes",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSavingAttrs(false);
    }
  }

  return (
    <div className="space-y-6">
      {feedback ? (
        <Alert
          tone={feedback.tone}
          title={feedback.title}
          action={
            <Button variant="ghost" size="sm" onClick={() => setFeedback(null)}>
              Dismiss
            </Button>
          }
        >
          {feedback.message}
        </Alert>
      ) : null}

      <SurfaceCard
        title="Categories"
        description={`Assign up to ${MAX_CATEGORIES_PER_PRODUCT} categories. Inactive or ancestor-hidden categories remain assignable but stay hidden on the storefront.`}
        headerAction={
          <Button variant="outline" size="sm" onClick={() => setCategoryDialogOpen(true)}>
            Manage categories
          </Button>
        }
      >
        {allCategoriesQuery.isLoading || assignedCategoriesQuery.isLoading ? (
          <Skeleton className="h-20 w-full" />
        ) : allCategoriesQuery.isError || assignedCategoriesQuery.isError ? (
          <ErrorState
            title="Unable to load categories"
            description={getMerchantErrorMessage(
              allCategoriesQuery.error ?? assignedCategoriesQuery.error,
            )}
            action={
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  void allCategoriesQuery.refetch();
                  void assignedCategoriesQuery.refetch();
                }}
              >
                Retry
              </Button>
            }
          />
        ) : (allCategoriesQuery.data?.items ?? []).length === 0 ? (
          <EmptyState
            title="No workspace categories"
            description="Create a category first to assign this product."
          />
        ) : (
          <div className="space-y-4">
            <div className="grid gap-1 sm:grid-cols-2">
              {(allCategoriesQuery.data?.items ?? []).map((cat) => {
                if (!cat.id) return null;
                return (
                  <Checkbox
                    key={cat.id}
                    checked={selectedCategoryIds.includes(cat.id)}
                    disabled={disabled || savingCats}
                    onChange={() => toggleCategory(cat.id!)}
                    label={
                      <span className="inline-flex flex-wrap items-center gap-2">
                        <span>{cat.title}</span>
                        {!cat.effectiveActive ? <Badge tone="neutral">Hidden</Badge> : null}
                      </span>
                    }
                    description={cat.slug}
                  />
                );
              })}
            </div>
            {!disabled ? (
              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
                <span className="text-xs text-ink-muted">
                  {selectedCategoryIds.length} / {MAX_CATEGORIES_PER_PRODUCT} selected
                </span>
                <Button
                  variant="primary"
                  size="sm"
                  loading={savingCats}
                  disabled={!categoriesDirty}
                  onClick={() => void saveCategories()}
                >
                  Save categories
                </Button>
              </div>
            ) : null}
          </div>
        )}
      </SurfaceCard>

      <SurfaceCard
        title="Descriptive attributes"
        description="Assign non-variant-axis specifications (e.g., Material, Care, Fit). Variant axes like Size or Color are managed in the Variants tab."
        headerAction={
          <Button variant="outline" size="sm" onClick={() => setAttributeDialogOpen(true)}>
            Manage attributes
          </Button>
        }
      >
        {allAttributesQuery.isLoading || assignedAttributesQuery.isLoading ? (
          <Skeleton className="h-24 w-full" />
        ) : allAttributesQuery.isError || assignedAttributesQuery.isError ? (
          <ErrorState
            title="Unable to load attributes"
            description={getMerchantErrorMessage(
              allAttributesQuery.error ?? assignedAttributesQuery.error,
            )}
            action={
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  void allAttributesQuery.refetch();
                  void assignedAttributesQuery.refetch();
                }}
              >
                Retry
              </Button>
            }
          />
        ) : descriptiveAttributes.length === 0 ? (
          <EmptyState
            title="No descriptive attributes"
            description="Create a non-variant-axis attribute to attach structured specifications."
          />
        ) : (
          <div className="space-y-4">
            {descriptiveAttributes.map((attr) => {
              const values = attr.values ?? [];
              const siblingIds = values.map((v) => v.id).filter((id): id is string => Boolean(id));
              return (
                <div key={attr.id} className="space-y-2 border-b border-border pb-3 last:border-0">
                  <div className="flex flex-wrap items-center gap-2">
                    <h3 className="text-sm font-semibold text-ink">{attr.label}</h3>
                    <Badge tone="neutral">{attr.type}</Badge>
                    <span className="text-xs text-ink-muted">
                      {attr.type === "SELECT" ? "Multi-select" : "Single value"}
                    </span>
                  </div>
                  {values.length === 0 ? (
                    <p className="text-xs text-ink-muted">
                      No values configured yet — use Manage attributes to add options.
                    </p>
                  ) : (
                    <div className="grid gap-1 sm:grid-cols-3">
                      {values.map((val) => {
                        if (!val.id) return null;
                        return (
                          <Checkbox
                            key={val.id}
                            checked={selectedAttrValueIds.includes(val.id)}
                            disabled={disabled || savingAttrs}
                            onChange={() => toggleAttributeValue(attr.type, siblingIds, val.id!)}
                            label={val.label}
                          />
                        );
                      })}
                    </div>
                  )}
                </div>
              );
            })}
            {!disabled ? (
              <div className="flex flex-wrap items-center justify-between gap-2 border-t border-border pt-3">
                <span className="text-xs text-ink-muted">
                  {selectedAttrValueIds.length} / {MAX_ATTRIBUTES_PER_PRODUCT} selected
                </span>
                <Button
                  variant="primary"
                  size="sm"
                  loading={savingAttrs}
                  disabled={!attributesDirty}
                  onClick={() => void saveAttributes()}
                >
                  Save attributes
                </Button>
              </div>
            ) : null}
          </div>
        )}
      </SurfaceCard>

      <CategoryManagerDialog
        open={categoryDialogOpen}
        onClose={() => setCategoryDialogOpen(false)}
        tenantId={tenantId}
        readOnly={readOnly}
      />

      <AttributeManagerDialog
        open={attributeDialogOpen}
        onClose={() => setAttributeDialogOpen(false)}
        tenantId={tenantId}
        readOnly={readOnly}
      />
    </div>
  );
}
