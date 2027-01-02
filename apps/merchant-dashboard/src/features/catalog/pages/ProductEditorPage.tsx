import { useEffect, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useNavigate, useParams } from "react-router";
import { ArrowLeft } from "lucide-react";
import type { CreateProductRequest, UpdateProductRequest } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  archiveCatalogProduct,
  createCatalogProduct,
  getCatalogProduct,
  updateCatalogProduct,
} from "../api/catalog-api";
import { formatCatalogTimestamp } from "../catalog-format";
import { ProductCustomizationSection } from "../components/ProductCustomizationSection";
import { ProductMediaSection } from "../components/ProductMediaSection";
import { ProductMetadataForm } from "../components/ProductMetadataForm";
import { ProductPublishPanel } from "../components/ProductPublishPanel";
import { ProductStatusBadge } from "../components/ProductStatusBadge";
import { ProductTaxonomyPanel } from "../components/ProductTaxonomyPanel";
import { ProductVariantsSection } from "../components/ProductVariantsSection";

type EditorTabId = "details" | "taxonomy" | "variants" | "customization" | "media" | "publish";

const EDITOR_TABS: readonly { readonly id: EditorTabId; readonly label: string }[] = [
  { id: "details", label: "Details" },
  { id: "taxonomy", label: "Categories & Attributes" },
  { id: "variants", label: "Variants & SKUs" },
  { id: "customization", label: "Customization" },
  { id: "media", label: "Media" },
  { id: "publish", label: "Publish & Collections" },
];

export function ProductEditorPage() {
  const { productId } = useParams<{ productId?: string }>();
  const isCreateMode = !productId;
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const { apiClient } = useMerchantRuntime();
  const {
    status: workspaceStatus,
    activeTenantId,
    activeWorkspace,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();

  const tenantId = activeTenantId ?? "";
  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canWrite = evaluator.hasPermission("CATALOG_WRITE");
  const readOnly = !canWrite;

  const [activeTab, setActiveTab] = useState<EditorTabId>("details");
  const [detailsDirty, setDetailsDirty] = useState(false);
  const [taxonomyDirty, setTaxonomyDirty] = useState(false);
  const [customizationDirty, setCustomizationDirty] = useState(false);
  const [mediaDirty, setMediaDirty] = useState(false);
  const [publishDirty, setPublishDirty] = useState(false);
  const hasUnsavedChanges =
    detailsDirty || taxonomyDirty || customizationDirty || mediaDirty || publishDirty;
  const [savingDetails, setSavingDetails] = useState(false);
  const [archiveOpen, setArchiveOpen] = useState(false);
  const [archiving, setArchiving] = useState(false);
  const [leaveConfirmOpen, setLeaveConfirmOpen] = useState(false);
  const [pendingTab, setPendingTab] = useState<EditorTabId | null>(null);
  const [serverFieldErrors, setServerFieldErrors] = useState<Readonly<Record<string, string>>>({});
  const [banner, setBanner] = useState<{
    readonly tone: "success" | "warning" | "danger" | "info";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);

  const productQuery = useQuery({
    queryKey: merchantQueryKeys.tenant(tenantId).productDetail(productId ?? ""),
    queryFn: ({ signal }) => getCatalogProduct(apiClient, productId!, signal),
    enabled: Boolean(!isCreateMode && tenantId && productId),
  });

  const product = productQuery.data;
  const isArchived = product?.status === "ARCHIVED";

  useEffect(() => {
    if (!hasUnsavedChanges) {
      return;
    }
    const handler = (event: BeforeUnloadEvent) => {
      event.preventDefault();
      event.returnValue = "";
    };
    window.addEventListener("beforeunload", handler);
    return () => window.removeEventListener("beforeunload", handler);
  }, [hasUnsavedChanges]);

  function handleBackNavigation() {
    if (hasUnsavedChanges) {
      setLeaveConfirmOpen(true);
      return;
    }
    navigate("/products");
  }

  function handleTabClick(tabId: EditorTabId) {
    if (tabId === activeTab) return;
    if (
      (activeTab === "details" && detailsDirty) ||
      (activeTab === "taxonomy" && taxonomyDirty) ||
      (activeTab === "customization" && customizationDirty) ||
      (activeTab === "media" && mediaDirty) ||
      (activeTab === "publish" && publishDirty)
    ) {
      setPendingTab(tabId);
      return;
    }
    setBanner(null);
    setActiveTab(tabId);
  }

  async function handleCreateProduct(payload: CreateProductRequest) {
    if (readOnly || savingDetails || !tenantId) return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSavingDetails(true);
    setBanner(null);
    setServerFieldErrors({});
    try {
      const created = await createCatalogProduct(apiClient, payload);
      if (!isScopeCurrent(scope)) return;
      setDetailsDirty(false);
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).products(),
      });
      if (created.id) {
        navigate(`/products/${created.id}`, { replace: true });
      }
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        setServerFieldErrors(err.fieldErrors);
        if (
          err.code === "TENANT_RESTRICTED" ||
          err.code === "PLAN_LIMIT_REACHED" ||
          ((err.status === 403 || err.status === 409) &&
            (err.detail.toLowerCase().includes("entitlement") ||
              err.detail.toLowerCase().includes("limit") ||
              err.detail.toLowerCase().includes("restricted")))
        ) {
          setBanner({
            tone: "warning",
            title: "Product creation restricted by plan or workspace policy",
            message:
              getMerchantErrorMessage(err) ||
              "Creating new products requires an active subscription within your max_products plan quota. Existing products can still be viewed, updated, or archived.",
          });
          return;
        }
      }
      setBanner({
        tone: "danger",
        title: "Unable to create product",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSavingDetails(false);
    }
  }

  async function handleUpdateProduct(payload: UpdateProductRequest) {
    if (readOnly || savingDetails || !product?.id || typeof product.version !== "number") return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setSavingDetails(true);
    setBanner(null);
    setServerFieldErrors({});
    try {
      const updated = await updateCatalogProduct(apiClient, product.id, product.version, payload);
      if (!isScopeCurrent(scope)) return;
      setDetailsDirty(false);
      queryClient.setQueryData(
        merchantQueryKeys.tenant(tenantId).productDetail(product.id),
        updated,
      );
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).products(),
      });
      setBanner({
        tone: "success",
        title: "Product details saved",
        message: `Saved version ${updated.version}.`,
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      if (isMerchantApiError(err)) {
        setServerFieldErrors(err.fieldErrors);
        if (err.kind === "PRECONDITION_FAILED") {
          setBanner({
            tone: "warning",
            title: "Product was updated elsewhere",
            message:
              "This product changed since you loaded it. Reload the latest version before saving again.",
            showReload: true,
          });
          return;
        }
      }
      setBanner({
        tone: "danger",
        title: "Unable to save product",
        message: getMerchantErrorMessage(err),
      });
    } finally {
      release();
      setSavingDetails(false);
    }
  }

  async function handleArchiveProduct() {
    if (readOnly || archiving || !product?.id || typeof product.version !== "number") return;
    const scope = captureRequestScope();
    const release = beginPendingMutation(tenantId);
    setArchiving(true);
    setBanner(null);
    try {
      const archived = await archiveCatalogProduct(apiClient, product.id, product.version);
      if (!isScopeCurrent(scope)) return;
      setArchiveOpen(false);
      setDetailsDirty(false);
      queryClient.setQueryData(
        merchantQueryKeys.tenant(tenantId).productDetail(product.id),
        archived,
      );
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).products(),
      });
      setBanner({
        tone: "success",
        title: "Product archived",
        message: "Historical metadata is preserved and active storefront selling has stopped.",
      });
    } catch (err) {
      if (!isScopeCurrent(scope)) return;
      setArchiveOpen(false);
      setBanner({
        tone: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED" ? "warning" : "danger",
        title:
          isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED"
            ? "Product was updated elsewhere"
            : "Unable to archive product",
        message: getMerchantErrorMessage(err),
        showReload: isMerchantApiError(err) && err.kind === "PRECONDITION_FAILED",
      });
    } finally {
      release();
      setArchiving(false);
    }
  }

  function handleTaxonomyVersionBump(nextVersion: number) {
    if (!product?.id) return;
    queryClient.setQueryData(merchantQueryKeys.tenant(tenantId).productDetail(product.id), {
      ...product,
      version: nextVersion,
    });
  }

  if (!isCreateMode && productQuery.isLoading) {
    return (
      <div className="space-y-6" aria-busy="true" aria-label="Loading product editor">
        <Skeleton className="h-10 w-64" />
        <Skeleton className="h-64 w-full" />
      </div>
    );
  }

  if (!isCreateMode && productQuery.isError) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="Product not available"
          breadcrumbs={[
            { label: "Overview", to: "/" },
            { label: "Products", to: "/products" },
            { label: "Unavailable" },
          ]}
        />
        <ErrorState
          title="Unable to load product"
          description={getMerchantErrorMessage(productQuery.error)}
          action={
            <div className="flex flex-wrap gap-2">
              <Button variant="outline" asChild>
                <Link to="/products">Back to products</Link>
              </Button>
              <Button variant="primary" onClick={() => void productQuery.refetch()}>
                Retry
              </Button>
            </div>
          }
        />
      </div>
    );
  }

  if (isCreateMode && readOnly) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="New product"
          breadcrumbs={[
            { label: "Overview", to: "/" },
            { label: "Products", to: "/products" },
            { label: "New" },
          ]}
        />
        <Alert tone="warning" title="Permission required">
          Your role in this workspace has read-only catalog access. `CATALOG_WRITE` is required to
          create products.
        </Alert>
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title={isCreateMode ? "New product" : (product?.title ?? "Product")}
        description={
          isCreateMode
            ? "Create a draft product before attaching categories, attributes, variants, add-ons, and media."
            : `${product?.slug ?? ""} · Last updated ${formatCatalogTimestamp(product?.updatedAt)}`
        }
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Products", to: "/products" },
          { label: isCreateMode ? "New" : (product?.title ?? "Edit") },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            {!isCreateMode && product ? (
              <>
                <ProductStatusBadge status={product.status} />
                <Badge tone="neutral">v{product.version}</Badge>
              </>
            ) : null}
            <Button variant="outline" size="md" onClick={handleBackNavigation}>
              <ArrowLeft className="h-4 w-4" aria-hidden="true" />
              Back to products
            </Button>
            {!isCreateMode && product && canWrite && !isArchived ? (
              <Button variant="outline" size="md" onClick={() => setArchiveOpen(true)}>
                Archive
              </Button>
            ) : null}
          </div>
        }
      />

      {banner ? (
        <Alert
          tone={banner.tone}
          title={banner.title}
          action={
            banner.showReload ? (
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  setBanner(null);
                  setDetailsDirty(false);
                  void productQuery.refetch();
                }}
              >
                Reload latest
              </Button>
            ) : (
              <Button variant="ghost" size="sm" onClick={() => setBanner(null)}>
                Dismiss
              </Button>
            )
          }
        >
          {banner.message}
        </Alert>
      ) : null}

      {isCreateMode ? (
        <Alert tone="info" title="Product quota & entitlement policy">
          New product creation requires an active workspace subscription and counts toward your
          plan&apos;s <code>max_products</code> quota. Archiving unused products releases capacity
          automatically.
        </Alert>
      ) : null}

      {!isCreateMode ? (
        <div
          role="tablist"
          aria-label="Product editor sections"
          className="flex flex-wrap gap-1 border-b border-border"
        >
          {EDITOR_TABS.map((tab) => {
            const selected = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                role="tab"
                aria-selected={selected}
                onClick={() => handleTabClick(tab.id)}
                className={`-mb-px whitespace-nowrap border-b-2 px-3.5 py-2.5 text-sm font-medium transition-colors focus-visible:outline-2 focus-visible:outline-offset-[-2px] focus-visible:outline-focus ${
                  selected
                    ? "border-accent text-ink"
                    : "border-transparent text-ink-muted hover:border-border-hover hover:text-ink"
                }`}
              >
                {tab.label}
              </button>
            );
          })}
        </div>
      ) : null}

      {isCreateMode || activeTab === "details" ? (
        <SurfaceCard
          title="Product metadata"
          description="Domain-neutral title, slug, description, tax classification, HSN code, country of origin, and COD eligibility."
        >
          <ProductMetadataForm
            key={isCreateMode ? "create" : `${product?.id ?? "unknown"}-v${product?.version ?? 0}`}
            mode={isCreateMode ? "create" : "edit"}
            product={product}
            readOnly={readOnly}
            saving={savingDetails}
            serverFieldErrors={serverFieldErrors}
            onDirtyChange={setDetailsDirty}
            onSubmitCreate={(payload) => void handleCreateProduct(payload)}
            onSubmitUpdate={(payload) => void handleUpdateProduct(payload)}
          />
        </SurfaceCard>
      ) : null}

      {!isCreateMode && product?.id && activeTab === "taxonomy" ? (
        <ProductTaxonomyPanel
          key={`${tenantId}:${product.id}`}
          tenantId={tenantId}
          productId={product.id}
          productVersion={product.version ?? 1}
          isArchived={isArchived}
          readOnly={readOnly}
          onProductVersionChange={handleTaxonomyVersionBump}
          onDirtyChange={setTaxonomyDirty}
        />
      ) : null}

      {!isCreateMode && product?.id && activeTab === "variants" ? (
        <ProductVariantsSection
          key={`${tenantId}:${product.id}`}
          tenantId={tenantId}
          productId={product.id}
          productSlug={product.slug ?? "sku"}
          isArchived={isArchived}
          readOnly={readOnly}
        />
      ) : null}

      {!isCreateMode && product?.id && activeTab === "customization" ? (
        <ProductCustomizationSection
          key={`${tenantId}:${product.id}`}
          tenantId={tenantId}
          productId={product.id}
          productVersion={product.version ?? 1}
          isArchived={isArchived}
          readOnly={readOnly}
          onProductVersionChange={handleTaxonomyVersionBump}
          onDirtyChange={setCustomizationDirty}
        />
      ) : null}

      {!isCreateMode && product?.id && activeTab === "media" ? (
        <ProductMediaSection
          key={`${tenantId}:${product.id}`}
          tenantId={tenantId}
          productId={product.id}
          productStatus={product.status}
          isArchived={isArchived}
          readOnly={readOnly}
          onDirtyChange={setMediaDirty}
        />
      ) : null}

      {!isCreateMode && product?.id && activeTab === "publish" ? (
        <ProductPublishPanel
          key={`${tenantId}:${product.id}`}
          tenantId={tenantId}
          product={product}
          isArchived={isArchived}
          readOnly={readOnly}
          onProductUpdated={(next) => {
            queryClient.setQueryData(
              merchantQueryKeys.tenant(tenantId).productDetail(product.id!),
              next,
            );
            void queryClient.invalidateQueries({
              queryKey: merchantQueryKeys.tenant(tenantId).products(),
            });
          }}
          onDirtyChange={setPublishDirty}
        />
      ) : null}

      <ConfirmDialog
        open={archiveOpen}
        onClose={() => {
          if (!archiving) setArchiveOpen(false);
        }}
        onConfirm={() => void handleArchiveProduct()}
        title="Archive product"
        description={`Archive "${product?.title ?? "this product"}"? Historical metadata is preserved, but it will stop active storefront selling.`}
        confirmLabel="Archive product"
        destructive
        loading={archiving}
      />

      <ConfirmDialog
        open={leaveConfirmOpen}
        onClose={() => setLeaveConfirmOpen(false)}
        onConfirm={() => {
          setLeaveConfirmOpen(false);
          setDetailsDirty(false);
          setTaxonomyDirty(false);
          setCustomizationDirty(false);
          setMediaDirty(false);
          setPublishDirty(false);
          navigate("/products");
        }}
        title="Discard unsaved changes?"
        description="You have unsaved edits on this product. Leaving will discard them."
        confirmLabel="Discard and leave"
        destructive
      />

      <ConfirmDialog
        open={pendingTab !== null}
        onClose={() => setPendingTab(null)}
        onConfirm={() => {
          const next = pendingTab;
          setPendingTab(null);
          setDetailsDirty(false);
          setTaxonomyDirty(false);
          setCustomizationDirty(false);
          setMediaDirty(false);
          setPublishDirty(false);
          setBanner(null);
          if (next) setActiveTab(next);
        }}
        title={
          activeTab === "details"
            ? "Discard unsaved details?"
            : activeTab === "taxonomy"
              ? "Discard unsaved taxonomy changes?"
              : activeTab === "media"
                ? "Discard unsaved media changes?"
                : activeTab === "publish"
                  ? "Discard unsaved publishing changes?"
                  : "Discard unsaved customization changes?"
        }
        description={
          activeTab === "details"
            ? "Switching tabs will discard your unsaved edits on the product details tab."
            : activeTab === "taxonomy"
              ? "Switching tabs will discard your unsaved category or attribute selections."
              : activeTab === "media"
                ? "Switching tabs will discard your unsaved upload draft or image edits on the media tab."
                : activeTab === "publish"
                  ? "Switching tabs will discard your unsaved size-guide selection."
                  : "Switching tabs will discard your unsaved add-on binding edits on the customization tab."
        }
        confirmLabel="Discard and switch"
        destructive
      />
    </div>
  );
}
