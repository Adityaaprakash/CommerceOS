import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link } from "react-router";
import { AlertCircle, CheckCircle2 } from "lucide-react";
import type { ProductResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, Field, Select, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getProductAddons } from "../api/addons-api";
import {
  listProductVariants,
  publishCatalogProduct,
  updateCatalogProduct,
} from "../api/catalog-api";
import {
  getCatalogCollection,
  listCatalogCollections,
  replaceCollectionProducts,
} from "../api/collections-api";
import { listProductImages } from "../api/media-api";
import { listSizeGuides } from "../api/size-guides-api";
import { evaluateProductPublicationReadiness } from "../validation/size-guide-validation";
import { ProductStatusBadge } from "./ProductStatusBadge";

export interface ProductPublishPanelProps {
  readonly tenantId: string;
  readonly product: ProductResponse;
  readonly isArchived: boolean;
  readonly readOnly: boolean;
  readonly onProductUpdated: (next: ProductResponse) => void;
  readonly onDirtyChange?: (dirty: boolean) => void;
}

export function ProductPublishPanel({
  tenantId,
  product,
  isArchived,
  readOnly,
  onProductUpdated,
  onDirtyChange,
}: ProductPublishPanelProps) {
  const { apiClient } = useMerchantRuntime();
  const { captureRequestScope, isScopeCurrent, beginPendingMutation } = useMerchantWorkspace();
  const queryClient = useQueryClient();
  const productId = product.id ?? "";
  const disabled = readOnly || isArchived;

  const [sizeGuideDraft, setSizeGuideDraft] = useState<string | null>(null);
  const [selectedCollectionId, setSelectedCollectionId] = useState("");
  const [publishConfirmOpen, setPublishConfirmOpen] = useState(false);
  const [saving, setSaving] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly violations?: readonly string[];
  } | null>(null);

  const variantsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "variants"] as const,
    queryFn: ({ signal }) => listProductVariants(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });
  const imagesQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "images"] as const,
    queryFn: ({ signal }) => listProductImages(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });
  const addonsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).productDetail(productId), "addons"] as const,
    queryFn: ({ signal }) => getProductAddons(apiClient, productId, signal),
    enabled: Boolean(tenantId && productId),
  });
  const sizeGuidesQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "sizeGuides",
      "list",
      "ACTIVE_PICKER",
    ] as const,
    queryFn: ({ signal }) => listSizeGuides(apiClient, { limit: 100 }, signal),
    enabled: Boolean(tenantId),
  });
  const collectionsListQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).all, "collections", "picker"] as const,
    queryFn: ({ signal }) => listCatalogCollections(apiClient, { limit: 100 }, signal),
    enabled: Boolean(tenantId),
  });
  const selectedCollectionQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).all,
      "collections",
      "detail",
      selectedCollectionId,
    ] as const,
    queryFn: ({ signal }) => getCatalogCollection(apiClient, selectedCollectionId, signal),
    enabled: Boolean(tenantId && selectedCollectionId),
  });

  const currentSizeGuideId = sizeGuideDraft ?? product.sizeGuideId ?? "";
  const readiness = useMemo(
    () =>
      evaluateProductPublicationReadiness({
        product,
        variants: variantsQuery.data?.items ?? [],
        images: imagesQuery.data?.items ?? [],
        bindings: addonsQuery.data?.bindings ?? [],
      }),
    [addonsQuery.data?.bindings, imagesQuery.data?.items, product, variantsQuery.data?.items],
  );

  const selectedCollection = selectedCollectionQuery.data;
  const isInSelectedCollection = Boolean(
    selectedCollection?.products?.some((p) => p.productId === productId),
  );

  async function handleSaveSizeGuide() {
    if (disabled || saving || sizeGuideDraft === null || typeof product.version !== "number")
      return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      const updated = await updateCatalogProduct(apiClient, productId, product.version, {
        ...(sizeGuideDraft ? { sizeGuideId: sizeGuideDraft } : { clearSizeGuide: true }),
      });
      if (!isScopeCurrent(scope)) return;
      setSizeGuideDraft(null);
      onDirtyChange?.(false);
      onProductUpdated(updated);
      setFeedback({
        tone: "success",
        title: "Size guide updated",
        message: updated.sizeGuideId
          ? `Assigned size guide template (product v${updated.version}).`
          : `Cleared size guide assignment (product v${updated.version}).`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title: "Unable to save size guide",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handleToggleCollectionMembership() {
    if (
      disabled ||
      saving ||
      !selectedCollection?.id ||
      typeof selectedCollection.version !== "number" ||
      selectedCollection.status === "ARCHIVED"
    ) {
      return;
    }
    const existingIds = (selectedCollection.products ?? [])
      .map((p) => p.productId)
      .filter((id): id is string => Boolean(id));
    const nextIds = isInSelectedCollection
      ? existingIds.filter((id) => id !== productId)
      : [...existingIds, productId];

    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      await replaceCollectionProducts(
        apiClient,
        selectedCollection.id,
        selectedCollection.version,
        {
          productIds: nextIds,
        },
      );
      if (!isScopeCurrent(scope)) return;
      await queryClient.invalidateQueries({
        queryKey: [...merchantQueryKeys.tenant(tenantId).all, "collections"],
      });
      setFeedback({
        tone: "success",
        title: isInSelectedCollection ? "Removed from collection" : "Added to collection",
        message: `Updated "${selectedCollection.title}" membership.`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title: "Unable to update collection membership",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSaving(false);
    }
  }

  async function handlePublishProduct() {
    if (disabled || saving || typeof product.version !== "number") return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSaving(true);
    setFeedback(null);
    try {
      const published = await publishCatalogProduct(apiClient, productId, product.version);
      if (!isScopeCurrent(scope)) return;
      setPublishConfirmOpen(false);
      onProductUpdated(published);
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).products(),
      });
      setFeedback({
        tone: "success",
        title: "Product published",
        message: `Product is now live on the storefront (v${published.version}).`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setPublishConfirmOpen(false);
      const violations = isMerchantApiError(err)
        ? err.violations.map((v) => v.message ?? v.pointer ?? "").filter(Boolean)
        : [];
      setFeedback({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title: "Publication rejected",
        message: getMerchantErrorMessage(err),
        violations: violations.length > 0 ? violations : undefined,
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
            <Button variant="ghost" size="sm" onClick={() => setFeedback(null)}>
              Dismiss
            </Button>
          }
        >
          <p>{feedback.message}</p>
          {feedback.violations && feedback.violations.length > 0 ? (
            <ul className="mt-2 list-disc space-y-1 pl-5 text-xs">
              {feedback.violations.map((v) => (
                <li key={v}>{v}</li>
              ))}
            </ul>
          ) : null}
        </Alert>
      ) : null}

      <SurfaceCard
        title="Publication status & advisory readiness"
        description="Advisory pre-flight checklist derived from loaded data. Backend validation on Publish remains authoritative."
        headerAction={<ProductStatusBadge status={product.status} />}
      >
        {variantsQuery.isLoading || imagesQuery.isLoading || addonsQuery.isLoading ? (
          <Skeleton className="h-28 w-full" />
        ) : (
          <div className="space-y-4">
            <ul className="space-y-2">
              {readiness.map((item) => (
                <li
                  key={item.id}
                  className="flex items-start gap-2.5 rounded-[6px] border border-border bg-surface-subtle/40 p-3 text-sm"
                >
                  {item.ready ? (
                    <CheckCircle2
                      className="mt-0.5 h-4 w-4 shrink-0 text-success"
                      aria-hidden="true"
                    />
                  ) : (
                    <AlertCircle
                      className="mt-0.5 h-4 w-4 shrink-0 text-warning"
                      aria-hidden="true"
                    />
                  )}
                  <div className="min-w-0">
                    <p className="font-medium text-ink">{item.label}</p>
                    <p className="text-xs text-ink-muted">{item.detail}</p>
                  </div>
                </li>
              ))}
            </ul>

            {product.status === "DRAFT" && !disabled ? (
              <div className="flex justify-end">
                <Button
                  variant="primary"
                  size="sm"
                  loading={saving}
                  disabled={sizeGuideDraft !== null}
                  onClick={() => setPublishConfirmOpen(true)}
                >
                  Publish product
                </Button>
              </div>
            ) : product.status === "PUBLISHED" ? (
              <Alert tone="info" title="Lifecycle note">
                Published products cannot be returned to Draft — the backend supports{" "}
                <code>DRAFT → PUBLISHED → ARCHIVED</code> only. Use Archive in the page header to
                stop active storefront selling while preserving historical orders and invoices.
              </Alert>
            ) : null}
          </div>
        )}
      </SurfaceCard>

      <SurfaceCard
        title="Size-guide association"
        description="Assign a reusable workspace measurement template to this product."
        headerAction={
          <Button variant="outline" size="sm" asChild>
            <Link to="/size-guides">Manage size guides</Link>
          </Button>
        }
      >
        <div className="flex flex-wrap items-end gap-3">
          <div className="min-w-[220px] flex-1">
            <Field label="Assigned size guide">
              <Select
                value={currentSizeGuideId}
                disabled={disabled || saving || sizeGuidesQuery.isLoading}
                onChange={(e) => {
                  const val = e.target.value;
                  setSizeGuideDraft(val);
                  onDirtyChange?.(val !== (product.sizeGuideId ?? ""));
                }}
              >
                <option value="">None</option>
                {(sizeGuidesQuery.data?.items ?? []).map((g) => (
                  <option key={g.id} value={g.id}>
                    {g.title} ({g.unitDefault}
                    {g.active ? "" : " · Inactive"})
                  </option>
                ))}
              </Select>
            </Field>
          </div>
          {!disabled ? (
            <Button
              variant="primary"
              size="md"
              loading={saving}
              disabled={sizeGuideDraft === null || sizeGuideDraft === (product.sizeGuideId ?? "")}
              onClick={() => void handleSaveSizeGuide()}
            >
              Save size guide
            </Button>
          ) : null}
        </div>
      </SurfaceCard>

      <SurfaceCard
        title="Collection membership"
        description="Select a single collection to inspect or update this product's membership (avoids fetching every collection detail)."
        headerAction={
          <Button variant="outline" size="sm" asChild>
            <Link to="/collections">Manage collections</Link>
          </Button>
        }
      >
        <div className="space-y-3">
          <Field label="Inspect collection">
            <Select
              value={selectedCollectionId}
              disabled={collectionsListQuery.isLoading}
              onChange={(e) => setSelectedCollectionId(e.target.value)}
            >
              <option value="">Select a collection…</option>
              {(collectionsListQuery.data?.items ?? []).map((c) => (
                <option key={c.id} value={c.id}>
                  {c.title} ({c.status})
                </option>
              ))}
            </Select>
          </Field>

          {selectedCollectionId && selectedCollectionQuery.isLoading ? (
            <Skeleton className="h-12 w-full" />
          ) : selectedCollection ? (
            <div className="flex flex-wrap items-center justify-between gap-2 rounded-[8px] border border-border bg-surface-subtle/40 p-3 text-sm">
              <div className="flex flex-wrap items-center gap-2">
                <span className="font-medium text-ink">{selectedCollection.title}</span>
                <ProductStatusBadge status={selectedCollection.status} />
                <Badge tone={isInSelectedCollection ? "success" : "neutral"}>
                  {isInSelectedCollection ? "Member" : "Not included"}
                </Badge>
              </div>
              {!disabled && selectedCollection.status !== "ARCHIVED" ? (
                <Button
                  variant={isInSelectedCollection ? "outline" : "primary"}
                  size="sm"
                  loading={saving}
                  onClick={() => void handleToggleCollectionMembership()}
                >
                  {isInSelectedCollection ? "Remove from collection" : "Add to collection"}
                </Button>
              ) : null}
            </div>
          ) : null}
        </div>
      </SurfaceCard>

      <ConfirmDialog
        open={publishConfirmOpen}
        onClose={() => {
          if (!saving) setPublishConfirmOpen(false);
        }}
        onConfirm={() => void handlePublishProduct()}
        title="Publish product?"
        description="Publishing runs authoritative backend validation and exposes this product on the storefront. Its URL slug becomes locked once published."
        confirmLabel="Publish product"
        loading={saving}
      />
    </div>
  );
}
