import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { Link, useSearchParams } from "react-router";
import { Plus, RefreshCw } from "lucide-react";
import type { ProductStatus, ProductSummaryResponse } from "@commerceos/api-client";
import { Alert, Badge, Button, EmptyState, ErrorState, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { ConfirmDialog } from "../../../components/feedback/ConfirmDialog";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { archiveCatalogProduct, listCatalogProducts } from "../api/catalog-api";
import {
  formatCatalogTimestamp,
  formatTaxClassLabel,
  isProductStatusFilter,
  PRODUCT_PAGE_SIZE_OPTIONS,
  PRODUCT_STATUS_OPTIONS,
} from "../catalog-format";
import { ProductDetailDrawer } from "../components/ProductDetailDrawer";
import { ProductStatusBadge } from "../components/ProductStatusBadge";

interface PaginationState {
  readonly scopeKey: string;
  readonly cursorStack: readonly (string | undefined)[];
}

function normalizePageSize(raw: string | null): number {
  if (!raw) {
    return 20;
  }
  const parsed = Number.parseInt(raw, 10);
  return (PRODUCT_PAGE_SIZE_OPTIONS as readonly number[]).includes(parsed) ? parsed : 20;
}

export function ProductsListPage() {
  const { apiClient } = useMerchantRuntime();
  const {
    status: workspaceStatus,
    activeTenantId,
    activeWorkspace,
    captureRequestScope,
    isScopeCurrent,
    beginPendingMutation,
  } = useMerchantWorkspace();
  const canWrite = createPermissionEvaluator(
    activeWorkspace,
    workspaceStatus === "ready",
  ).hasPermission("CATALOG_WRITE");
  const queryClient = useQueryClient();
  const [searchParams, setSearchParams] = useSearchParams();

  const rawStatus = searchParams.get("status");
  const statusFilter: ProductStatus | undefined = isProductStatusFilter(rawStatus)
    ? rawStatus
    : undefined;
  const pageSize = normalizePageSize(searchParams.get("limit"));
  const tenantId = activeTenantId ?? "";
  const scopeKey = `${tenantId}|${statusFilter ?? "ALL"}|${pageSize}`;

  const [pagination, setPagination] = useState<PaginationState>({
    scopeKey,
    cursorStack: [undefined],
  });
  const [loadedPageFilter, setLoadedPageFilter] = useState("");
  const [inspectedProduct, setInspectedProduct] = useState<{
    readonly tenantId: string;
    readonly product: ProductSummaryResponse;
  } | null>(null);
  const [archiveTarget, setArchiveTarget] = useState<{
    readonly tenantId: string;
    readonly product: ProductSummaryResponse;
  } | null>(null);
  const [isArchiving, setIsArchiving] = useState(false);
  const [feedback, setFeedback] = useState<{
    readonly tenantId: string;
    readonly tone: "success" | "danger" | "warning" | "info";
    readonly title: string;
    readonly message: string;
    readonly showReload?: boolean;
  } | null>(null);

  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];
  const currentPageIndex = cursorStack.length;

  const productsQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).products(),
      "list",
      { status: statusFilter ?? "ALL", cursor: currentCursor ?? null, limit: pageSize },
    ] as const,
    queryFn: ({ signal }) =>
      listCatalogProducts(
        apiClient,
        { status: statusFilter, cursor: currentCursor, limit: pageSize },
        signal,
      ),
    enabled: Boolean(tenantId),
  });

  const allItems = useMemo(() => productsQuery.data?.items ?? [], [productsQuery.data?.items]);
  const normalizedFilter = loadedPageFilter.trim().toLowerCase();
  const visibleItems = useMemo(() => {
    if (!normalizedFilter) {
      return allItems;
    }
    return allItems.filter((item) => {
      const title = item.title?.toLowerCase() ?? "";
      const slug = item.slug?.toLowerCase() ?? "";
      const hsn = item.hsnCode?.toLowerCase() ?? "";
      return (
        title.includes(normalizedFilter) ||
        slug.includes(normalizedFilter) ||
        hsn.includes(normalizedFilter)
      );
    });
  }, [allItems, normalizedFilter]);

  const activeFeedback = feedback?.tenantId === tenantId ? feedback : null;
  const activeInspected = inspectedProduct?.tenantId === tenantId ? inspectedProduct.product : null;
  const activeArchiveTarget = archiveTarget?.tenantId === tenantId ? archiveTarget.product : null;

  const invalidCursorDetected =
    productsQuery.isError &&
    currentCursor !== undefined &&
    isMerchantApiError(productsQuery.error) &&
    (productsQuery.error.kind === "VALIDATION" || productsQuery.error.status === 400);

  function updateFilterParams(nextStatus: ProductStatus | "", nextLimit: number) {
    const next = new URLSearchParams(searchParams);
    if (nextStatus) {
      next.set("status", nextStatus);
    } else {
      next.delete("status");
    }
    if (nextLimit !== 20) {
      next.set("limit", String(nextLimit));
    } else {
      next.delete("limit");
    }
    next.delete("cursor");
    setPagination({
      scopeKey: `${tenantId}|${nextStatus || "ALL"}|${nextLimit}`,
      cursorStack: [undefined],
    });
    setFeedback(null);
    setSearchParams(next, { replace: true });
  }

  function resetToFirstPage() {
    setPagination({ scopeKey, cursorStack: [undefined] });
    setFeedback(null);
  }

  function handleNextPage() {
    const nextCursor = productsQuery.data?.nextCursor;
    if (!productsQuery.data?.hasMore || !nextCursor) {
      return;
    }
    setPagination({ scopeKey, cursorStack: [...cursorStack, nextCursor] });
  }

  function handlePreviousPage() {
    if (cursorStack.length <= 1) {
      return;
    }
    setPagination({ scopeKey, cursorStack: cursorStack.slice(0, -1) });
  }

  async function confirmArchiveProduct() {
    if (!activeArchiveTarget || !tenantId || isArchiving) {
      return;
    }
    const target = activeArchiveTarget;
    const expectedVersion = target.version;
    if (!target.id || typeof expectedVersion !== "number") {
      setArchiveTarget(null);
      setFeedback({
        tenantId,
        tone: "danger",
        title: "Cannot archive product",
        message: "The product version is missing. Reload the catalog and try again.",
        showReload: true,
      });
      return;
    }

    const requestScope = captureRequestScope();
    const releaseMutation = beginPendingMutation(tenantId);
    setIsArchiving(true);
    setFeedback(null);

    try {
      const updated = await archiveCatalogProduct(apiClient, target.id, expectedVersion);
      if (!isScopeCurrent(requestScope)) {
        return;
      }
      setArchiveTarget(null);
      setInspectedProduct((prev) =>
        prev?.tenantId === tenantId && prev.product.id === target.id
          ? {
              tenantId,
              product: {
                ...prev.product,
                status: updated.status,
                version: updated.version,
                updatedAt: updated.updatedAt,
              },
            }
          : prev,
      );
      await queryClient.invalidateQueries({
        queryKey: merchantQueryKeys.tenant(tenantId).products(),
      });
      if (!isScopeCurrent(requestScope)) {
        return;
      }
      setFeedback({
        tenantId,
        tone: "success",
        title: "Product archived",
        message: `"${target.title ?? "Product"}" was archived. Historical metadata has been preserved.`,
      });
    } catch (error) {
      if (!isScopeCurrent(requestScope)) {
        return;
      }
      setArchiveTarget(null);
      if (isMerchantApiError(error) && error.kind === "PRECONDITION_FAILED") {
        setFeedback({
          tenantId,
          tone: "warning",
          title: "Product was updated elsewhere",
          message:
            "This product changed since you loaded the page. Refresh the catalog and try archiving again.",
          showReload: true,
        });
      } else {
        setFeedback({
          tenantId,
          tone: "danger",
          title: "Unable to archive product",
          message: getMerchantErrorMessage(error),
        });
      }
    } finally {
      releaseMutation();
      setIsArchiving(false);
    }
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Products"
        description={`Manage catalog entries in ${activeWorkspace?.name ?? "your workspace"}. Listed newest first from the live catalog API.`}
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Products" }]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Badge tone="neutral">Newest first</Badge>
            <Button
              variant="outline"
              size="md"
              onClick={() => {
                setFeedback(null);
                void productsQuery.refetch();
              }}
              loading={productsQuery.isFetching && !productsQuery.isLoading}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
            <PermissionGate anyOf={["CATALOG_WRITE"]} mode="hide">
              <Button asChild variant="primary" size="md">
                <Link to="/products/new">
                  <Plus className="h-4 w-4" aria-hidden="true" />
                  Add product
                </Link>
              </Button>
            </PermissionGate>
          </div>
        }
      />

      {activeFeedback ? (
        <Alert
          tone={activeFeedback.tone}
          title={activeFeedback.title}
          action={
            activeFeedback.showReload ? (
              <Button
                variant="outline"
                size="sm"
                onClick={() => {
                  setFeedback(null);
                  void queryClient.invalidateQueries({
                    queryKey: merchantQueryKeys.tenant(tenantId).products(),
                  });
                }}
              >
                Reload catalog
              </Button>
            ) : (
              <Button variant="ghost" size="sm" onClick={() => setFeedback(null)}>
                Dismiss
              </Button>
            )
          }
        >
          {activeFeedback.message}
        </Alert>
      ) : null}

      <SurfaceCard
        title="Catalog inventory"
        description="Status filtering uses the backend API. Text filtering applies only to items loaded on the current page. Prices, stock, and thumbnails are intentionally omitted because the summary listing endpoint does not return them."
      >
        {productsQuery.isError ? (
          invalidCursorDetected ? (
            <Alert
              tone="warning"
              title="Pagination cursor expired or invalid"
              action={
                <Button variant="outline" size="sm" onClick={resetToFirstPage}>
                  Reset to first page
                </Button>
              }
            >
              The requested page cursor is no longer valid for this workspace or filter selection.
            </Alert>
          ) : (
            <ErrorState
              title="Unable to load products"
              description={getMerchantErrorMessage(productsQuery.error)}
              action={
                <Button
                  variant="outline"
                  size="md"
                  onClick={() => {
                    void productsQuery.refetch();
                  }}
                >
                  Retry
                </Button>
              }
            />
          )
        ) : (
          <DataTableContainer
            caption="Merchant products ordered newest first"
            toolbar={
              <DataTableToolbar
                searchValue={loadedPageFilter}
                onSearchChange={setLoadedPageFilter}
                searchPlaceholder="Filter loaded page by title, slug, or HSN…"
                searchLabel="Filter loaded page by title, slug, or HSN"
                filterSlot={
                  <>
                    <div className="min-w-[140px]">
                      <label htmlFor="products-status-filter" className="sr-only">
                        Filter by status
                      </label>
                      <Select
                        id="products-status-filter"
                        className="min-h-10 py-1.5 text-sm"
                        value={statusFilter ?? ""}
                        onChange={(event) => {
                          const nextVal = event.target.value;
                          updateFilterParams(
                            isProductStatusFilter(nextVal) ? nextVal : "",
                            pageSize,
                          );
                        }}
                      >
                        <option value="">All statuses</option>
                        {PRODUCT_STATUS_OPTIONS.map((opt) => (
                          <option key={opt.value} value={opt.value}>
                            {opt.label}
                          </option>
                        ))}
                      </Select>
                    </div>
                    <div className="min-w-[120px]">
                      <label htmlFor="products-page-size" className="sr-only">
                        Rows per page
                      </label>
                      <Select
                        id="products-page-size"
                        className="min-h-10 py-1.5 text-sm"
                        value={String(pageSize)}
                        onChange={(event) => {
                          const nextSize = normalizePageSize(event.target.value);
                          updateFilterParams(statusFilter ?? "", nextSize);
                        }}
                      >
                        {PRODUCT_PAGE_SIZE_OPTIONS.map((size) => (
                          <option key={size} value={String(size)}>
                            {size} per page
                          </option>
                        ))}
                      </Select>
                    </div>
                  </>
                }
                actionSlot={
                  statusFilter || loadedPageFilter ? (
                    <Button
                      variant="ghost"
                      size="sm"
                      onClick={() => {
                        setLoadedPageFilter("");
                        if (statusFilter) {
                          updateFilterParams("", pageSize);
                        }
                      }}
                    >
                      Clear filters
                    </Button>
                  ) : null
                }
              />
            }
            pagination={
              allItems.length > 0 || currentPageIndex > 1
                ? {
                    hasPrevious: cursorStack.length > 1 && !productsQuery.isFetching,
                    hasNext: Boolean(productsQuery.data?.hasMore) && !productsQuery.isFetching,
                    onPrevious: handlePreviousPage,
                    onNext: handleNextPage,
                    pageLabel: `Page ${currentPageIndex} (${allItems.length} loaded)`,
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Product</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell>Tax / HSN</DataTableHeaderCell>
                <DataTableHeaderCell>Origin</DataTableHeaderCell>
                <DataTableHeaderCell>COD</DataTableHeaderCell>
                <DataTableHeaderCell>Updated</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Actions</DataTableHeaderCell>
              </tr>
            </thead>
            {productsQuery.isLoading ? (
              <DataTableLoadingRows columns={7} rows={5} />
            ) : allItems.length === 0 ? (
              <tbody>
                <tr>
                  <td colSpan={7} className="p-6">
                    <EmptyState
                      title={
                        statusFilter ? "No matching products" : "No products in this workspace"
                      }
                      description={
                        statusFilter
                          ? "No products match the selected status filter on this page."
                          : "This workspace does not have any products yet. Product creation arrives in Phase 9B.2."
                      }
                      action={
                        statusFilter ? (
                          <Button
                            variant="outline"
                            size="md"
                            onClick={() => updateFilterParams("", pageSize)}
                          >
                            Show all statuses
                          </Button>
                        ) : undefined
                      }
                    />
                  </td>
                </tr>
              </tbody>
            ) : visibleItems.length === 0 ? (
              <DataTableEmptyRow
                colSpan={7}
                title="No items on this page match your text filter"
                description="Text filtering only checks products loaded on the current page. Clear the filter or move to the next page."
              />
            ) : (
              <tbody>
                {visibleItems.map((product) => (
                  <tr
                    key={product.id ?? product.slug}
                    className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                  >
                    <td className="min-w-[220px] px-4 py-3">
                      <Link
                        to={`/products/${product.id}`}
                        className="block focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                      >
                        <span className="block font-medium text-ink hover:underline underline-offset-2">
                          {product.title}
                        </span>
                        <span className="block break-all font-mono text-xs text-ink-muted">
                          {product.slug}
                        </span>
                      </Link>
                    </td>
                    <td className="whitespace-nowrap px-4 py-3">
                      <ProductStatusBadge status={product.status} />
                    </td>
                    <td className="whitespace-nowrap px-4 py-3 text-sm text-ink">
                      <span className="block">{formatTaxClassLabel(product.taxClass)}</span>
                      <span className="block font-mono text-xs text-ink-muted">
                        {product.hsnCode || "—"}
                      </span>
                    </td>
                    <td className="whitespace-nowrap px-4 py-3 text-sm text-ink">
                      {product.countryOfOrigin || "—"}
                    </td>
                    <td className="whitespace-nowrap px-4 py-3 text-sm text-ink">
                      {product.codAllowed ? "Allowed" : "No"}
                    </td>
                    <td className="whitespace-nowrap px-4 py-3 text-xs text-ink-muted">
                      {formatCatalogTimestamp(product.updatedAt)}
                    </td>
                    <td className="whitespace-nowrap px-4 py-3 text-right">
                      <div className="inline-flex items-center justify-end gap-2">
                        <Button asChild variant="outline" size="sm">
                          <Link to={`/products/${product.id}`}>{canWrite ? "Edit" : "View"}</Link>
                        </Button>
                        <Button
                          variant="ghost"
                          size="sm"
                          onClick={() => setInspectedProduct({ tenantId, product })}
                        >
                          Inspect
                        </Button>
                        <PermissionGate anyOf={["CATALOG_WRITE"]} mode="hide">
                          {product.status !== "ARCHIVED" ? (
                            <Button
                              variant="ghost"
                              size="sm"
                              onClick={() => setArchiveTarget({ tenantId, product })}
                            >
                              Archive
                            </Button>
                          ) : null}
                        </PermissionGate>
                      </div>
                    </td>
                  </tr>
                ))}
              </tbody>
            )}
          </DataTableContainer>
        )}
      </SurfaceCard>

      <Alert tone="info" title="Upcoming catalog modules">
        Customization add-ons arrive in Phase 9B.3, media uploads in 9B.4, and collections, size
        guides, and full publication controls in 9B.5.
      </Alert>

      <ProductDetailDrawer
        tenantId={tenantId}
        productSummary={activeInspected}
        onClose={() => setInspectedProduct(null)}
        onRequestArchive={(product) => setArchiveTarget({ tenantId, product })}
      />

      <ConfirmDialog
        open={Boolean(activeArchiveTarget)}
        onClose={() => {
          if (!isArchiving) {
            setArchiveTarget(null);
          }
        }}
        onConfirm={() => {
          void confirmArchiveProduct();
        }}
        title="Archive product"
        description={
          activeArchiveTarget
            ? `Archive "${activeArchiveTarget.title ?? "this product"}"? Historical metadata is preserved, but it will no longer be actively sold. Products whose variants are required by published add-ons cannot be archived.`
            : ""
        }
        confirmLabel="Archive product"
        destructive
        loading={isArchiving}
      />
    </div>
  );
}
