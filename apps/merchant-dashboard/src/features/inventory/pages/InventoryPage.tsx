import { useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { Alert, Badge, Button, EmptyState, ErrorState, Select } from "@commerceos/ui";
import type { InventoryItemResponse } from "@commerceos/api-client";
import { Link, useLocation, useSearchParams } from "react-router";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
  QuantityCell,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { listInventory } from "../api/inventory-api";
import { StockAdjustmentDialog } from "../components/StockAdjustmentDialog";
import {
  formatInventoryTimestamp,
  inventoryAvailabilityDetail,
  inventoryStatus,
  INVENTORY_PAGE_SIZE_OPTIONS,
  matchesInventoryText,
} from "../inventory-format";

interface PaginationState {
  readonly scopeKey: string;
  readonly cursorStack: readonly (string | undefined)[];
}

function toPageSize(value: string | null): number {
  if (!value) return 20;
  const parsed = Number.parseInt(value, 10);
  return INVENTORY_PAGE_SIZE_OPTIONS.includes(
    parsed as (typeof INVENTORY_PAGE_SIZE_OPTIONS)[number],
  )
    ? parsed
    : 20;
}

function buildSanitizedListSearch(search: string): string {
  const input = new URLSearchParams(search);
  const out = new URLSearchParams();
  if (input.get("lowStock") === "true") out.set("lowStock", "true");
  const limit = toPageSize(input.get("limit"));
  if (limit !== 20) out.set("limit", String(limit));
  const variantId = input.get("variantId")?.trim();
  if (variantId) out.set("variantId", variantId);
  const encoded = out.toString();
  return encoded ? `?${encoded}` : "";
}

function InventoryQuantityHeader({
  label,
  help,
}: {
  readonly label: string;
  readonly help: string;
}) {
  return <span title={help}>{label}</span>;
}

function InventoryRow({
  item,
  returnSearch,
  onAdjust,
}: {
  readonly item: InventoryItemResponse;
  readonly returnSearch: string;
  readonly onAdjust: (id: string) => void;
}) {
  const status = inventoryStatus(item);
  const detailHint = inventoryAvailabilityDetail(item);
  return (
    <tr className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60">
      <td className="min-w-[220px] px-4 py-3">
        {item.id ? (
          <Link
            to={`/inventory/${item.id}`}
            state={returnSearch ? { inventoryReturnSearch: returnSearch } : undefined}
            className="block rounded-[2px] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
          >
            <span className="block font-medium text-ink hover:underline underline-offset-2">
              {item.productTitle || "Untitled product"}
            </span>
          </Link>
        ) : (
          <span className="block font-medium text-ink">
            {item.productTitle || "Untitled product"}
          </span>
        )}
        <span className="block break-all font-mono text-xs text-ink-muted">
          {item.sku || "SKU unavailable"}
        </span>
        <PermissionGate anyOf={["INVENTORY_MANAGE", "INVENTORY_FULFILMENT_ADJUST"]}>
          {item.id ? (
            <Button
              variant="ghost"
              size="sm"
              aria-label={`Adjust stock for ${item.sku || item.productTitle || "item"}`}
              onClick={() => onAdjust(item.id!)}
            >
              Adjust stock
            </Button>
          ) : null}
        </PermissionGate>
      </td>
      <td className="whitespace-nowrap px-4 py-3 text-sm text-ink-muted">
        {item.locationName || item.locationCode || "—"}
      </td>
      <td className="px-4 py-3 text-right">
        <QuantityCell value={item.onHand ?? 0} />
      </td>
      <td className="px-4 py-3 text-right">
        <QuantityCell value={item.reserved ?? 0} />
      </td>
      <td className="px-4 py-3 text-right">
        <QuantityCell value={item.allocated ?? 0} />
      </td>
      <td className="px-4 py-3 text-right">
        <QuantityCell value={item.quarantine ?? 0} />
      </td>
      <td className="px-4 py-3 text-right">
        <QuantityCell value={item.available ?? 0} className="font-semibold" />
      </td>
      <td className="px-4 py-3 text-right">
        <QuantityCell value={item.threshold ?? 0} />
      </td>
      <td className="min-w-[160px] px-4 py-3">
        <div className="space-y-1">
          <Badge tone={status.tone}>{status.label}</Badge>
          {item.available !== undefined && (item.available <= 0 || item.lowStock) ? (
            <p className="text-[11px] leading-snug text-ink-muted">{detailHint}</p>
          ) : null}
        </div>
      </td>
      <td className="whitespace-nowrap px-4 py-3 text-xs text-ink-muted">
        {formatInventoryTimestamp(item.updatedAt)}
      </td>
    </tr>
  );
}

export function InventoryPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";
  const location = useLocation();
  const [searchParams, setSearchParams] = useSearchParams();
  const lowStock: "" | "true" = searchParams.get("lowStock") === "true" ? "true" : "";
  const variantIdFilter = searchParams.get("variantId")?.trim() || undefined;
  const pageSize = toPageSize(searchParams.get("limit"));
  const sanitizedReturnSearch = useMemo(
    () => buildSanitizedListSearch(location.search),
    [location.search],
  );
  const [textFilter, setTextFilter] = useState("");
  const [adjustment, setAdjustment] = useState<{
    readonly tenantId: string;
    readonly inventoryId: string;
  } | null>(null);
  const [feedback, setFeedback] = useState<{
    readonly tenantId: string;
    readonly message: string;
  } | null>(null);
  const scopeKey = `${tenantId}|${lowStock}|${variantIdFilter ?? ""}|${pageSize}`;
  const [pagination, setPagination] = useState<PaginationState>({
    scopeKey,
    cursorStack: [undefined],
  });
  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];

  const inventoryQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).inventoryList(),
      {
        lowStock: lowStock === "true",
        variantId: variantIdFilter ?? null,
        cursor: currentCursor ?? null,
        limit: pageSize,
      },
    ] as const,
    queryFn: ({ signal }) =>
      listInventory(
        apiClient,
        {
          lowStock: lowStock === "true" ? true : undefined,
          variantId: variantIdFilter,
          cursor: currentCursor,
          limit: pageSize,
        },
        signal,
      ),
    enabled: Boolean(tenantId),
  });

  const items = useMemo(() => inventoryQuery.data?.items ?? [], [inventoryQuery.data?.items]);
  const visibleItems = useMemo(
    () => items.filter((item) => matchesInventoryText(item, textFilter)),
    [items, textFilter],
  );
  const invalidCursor =
    inventoryQuery.isError &&
    currentCursor !== undefined &&
    isMerchantApiError(inventoryQuery.error) &&
    (inventoryQuery.error.status === 400 || inventoryQuery.error.kind === "VALIDATION");

  function resetPaging(
    nextLowStock = lowStock,
    nextPageSize = pageSize,
    nextVariantId = variantIdFilter,
  ) {
    setPagination({
      scopeKey: `${tenantId}|${nextLowStock}|${nextVariantId ?? ""}|${nextPageSize}`,
      cursorStack: [undefined],
    });
  }

  function updateQueryFilters(
    nextLowStock: "" | "true",
    nextPageSize: number,
    nextVariantId: string | undefined = variantIdFilter,
  ) {
    const next = new URLSearchParams(searchParams);
    if (nextLowStock === "true") {
      next.set("lowStock", "true");
    } else {
      next.delete("lowStock");
    }
    if (nextPageSize !== 20) {
      next.set("limit", String(nextPageSize));
    } else {
      next.delete("limit");
    }
    if (nextVariantId) {
      next.set("variantId", nextVariantId);
    } else {
      next.delete("variantId");
    }
    next.delete("cursor");
    resetPaging(nextLowStock, nextPageSize, nextVariantId);
    setSearchParams(next, { replace: true });
  }

  function clearFilters() {
    setTextFilter("");
    updateQueryFilters("", pageSize, undefined);
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Inventory"
        description={`Authoritative stock balances for ${activeWorkspace?.name ?? "the active workspace"}. Available stock is provided by the inventory service; quarantine is not sellable.`}
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Inventory" }]}
        actions={
          <Button
            variant="outline"
            size="md"
            onClick={() => void inventoryQuery.refetch()}
            loading={inventoryQuery.isFetching && !inventoryQuery.isLoading}
          >
            <RefreshCw className="h-4 w-4" aria-hidden="true" />
            Refresh
          </Button>
        }
      />
      {feedback?.tenantId === tenantId ? (
        <Alert
          tone="success"
          title="Stock adjusted"
          action={
            <Button variant="ghost" onClick={() => setFeedback(null)}>
              Dismiss
            </Button>
          }
        >
          {feedback.message}
        </Alert>
      ) : null}
      <SurfaceCard
        title="Stock balances"
        description={
          lowStock === "true"
            ? "Showing current-page items matching Available <= Threshold (inclusive, including out-of-stock SKUs with 0 available). Store-wide totals across pages are not computed by the keyset API; restocking above threshold removes an item on refresh."
            : "Balances are keyset-paginated by the inventory API. Product and SKU filtering searches only rows loaded on this page."
        }
      >
        {variantIdFilter ? (
          <Alert
            tone="info"
            title="Filtered to a specific SKU variant"
            className="mb-4"
            action={
              <Button
                variant="outline"
                size="sm"
                onClick={() => updateQueryFilters(lowStock, pageSize, undefined)}
              >
                Show all variants
              </Button>
            }
          >
            Showing inventory records for the selected catalog variant.
          </Alert>
        ) : null}
        {inventoryQuery.isError ? (
          invalidCursor ? (
            <ErrorState
              title="Pagination cursor expired or invalid"
              description="The requested inventory page is no longer valid. Return to the first page and try again."
              action={
                <Button variant="outline" onClick={() => resetPaging()}>
                  Reset to first page
                </Button>
              }
            />
          ) : (
            <ErrorState
              title="Unable to load inventory"
              description={getMerchantErrorMessage(inventoryQuery.error)}
              action={
                <Button variant="outline" onClick={() => void inventoryQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          )
        ) : (
          <DataTableContainer
            caption="Tenant inventory balances"
            toolbar={
              <DataTableToolbar
                searchValue={textFilter}
                onSearchChange={setTextFilter}
                searchPlaceholder="Filter this page by product or SKU…"
                searchLabel="Filter loaded inventory by product or SKU"
                filterSlot={
                  <>
                    <div className="min-w-[150px]">
                      <label htmlFor="inventory-low-stock" className="sr-only">
                        Stock status
                      </label>
                      <Select
                        id="inventory-low-stock"
                        value={lowStock}
                        onChange={(event) => {
                          const next = event.target.value === "true" ? "true" : "";
                          updateQueryFilters(next, pageSize);
                        }}
                      >
                        <option value="">All stock states</option>
                        <option value="true">Low stock only</option>
                      </Select>
                    </div>
                    <div className="min-w-[120px]">
                      <label htmlFor="inventory-page-size" className="sr-only">
                        Rows per page
                      </label>
                      <Select
                        id="inventory-page-size"
                        value={String(pageSize)}
                        onChange={(event) => {
                          const next = toPageSize(event.target.value);
                          updateQueryFilters(lowStock, next);
                        }}
                      >
                        {INVENTORY_PAGE_SIZE_OPTIONS.map((size) => (
                          <option key={size} value={size}>
                            {size} per page
                          </option>
                        ))}
                      </Select>
                    </div>
                  </>
                }
                actionSlot={
                  textFilter || lowStock || variantIdFilter ? (
                    <Button variant="ghost" size="sm" onClick={clearFilters}>
                      Clear filters
                    </Button>
                  ) : null
                }
              />
            }
            pagination={
              items.length > 0 || cursorStack.length > 1
                ? {
                    hasPrevious: cursorStack.length > 1 && !inventoryQuery.isFetching,
                    hasNext: Boolean(inventoryQuery.data?.hasMore) && !inventoryQuery.isFetching,
                    onPrevious: () =>
                      setPagination({ scopeKey, cursorStack: cursorStack.slice(0, -1) }),
                    onNext: () => {
                      const next = inventoryQuery.data?.nextCursor;
                      if (next) setPagination({ scopeKey, cursorStack: [...cursorStack, next] });
                    },
                    pageLabel: `Page ${cursorStack.length} (${items.length} loaded)`,
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Product / SKU</DataTableHeaderCell>
                <DataTableHeaderCell>Location</DataTableHeaderCell>
                <DataTableHeaderCell align="right">
                  <InventoryQuantityHeader
                    label="On hand"
                    help="Physical units currently recorded at this location."
                  />
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right">
                  <InventoryQuantityHeader
                    label="Reserved"
                    help="Units held for active reservations; not available to sell."
                  />
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right">
                  <InventoryQuantityHeader
                    label="Allocated"
                    help="Units committed to fulfilment; not available to sell."
                  />
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right">
                  <InventoryQuantityHeader
                    label="Quarantine"
                    help="Units isolated from sale; not included in sellable availability."
                  />
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right">
                  <InventoryQuantityHeader
                    label="Available"
                    help="Authoritative sellable quantity returned by the inventory service."
                  />
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right">Threshold</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell>Updated</DataTableHeaderCell>
              </tr>
            </thead>
            {inventoryQuery.isLoading ? (
              <DataTableLoadingRows columns={10} rows={5} />
            ) : items.length === 0 ? (
              <tbody>
                <tr>
                  <td colSpan={10} className="p-6">
                    <EmptyState
                      title={
                        cursorStack.length > 1
                          ? "No remaining items on this page"
                          : lowStock
                            ? "No low-stock items"
                            : "No tracked inventory"
                      }
                      description={
                        cursorStack.length > 1
                          ? "Stock changes or threshold updates moved items out of this page. Return to the first page to view current results."
                          : lowStock
                            ? "No inventory items match the low-stock filter in this workspace."
                            : "Tracked SKU balances will appear here when the inventory service has initialized them."
                      }
                      action={
                        cursorStack.length > 1 ? (
                          <Button variant="outline" onClick={() => resetPaging()}>
                            Reset to first page
                          </Button>
                        ) : lowStock ? (
                          <Button
                            variant="outline"
                            onClick={() => updateQueryFilters("", pageSize)}
                          >
                            Show all inventory
                          </Button>
                        ) : undefined
                      }
                    />
                  </td>
                </tr>
              </tbody>
            ) : visibleItems.length === 0 ? (
              <DataTableEmptyRow
                colSpan={10}
                title="No loaded rows match this filter"
                description="Product and SKU filtering applies only to the currently loaded server page."
              />
            ) : (
              <tbody>
                {visibleItems.map((item) => (
                  <InventoryRow
                    key={item.id}
                    item={item}
                    returnSearch={sanitizedReturnSearch}
                    onAdjust={(id) => setAdjustment({ tenantId, inventoryId: id })}
                  />
                ))}
              </tbody>
            )}
          </DataTableContainer>
        )}
      </SurfaceCard>
      {adjustment?.tenantId === tenantId ? (
        <StockAdjustmentDialog
          key={`${tenantId}|${adjustment.inventoryId}`}
          inventoryId={adjustment.inventoryId}
          onClose={() => setAdjustment(null)}
          onSuccess={(message) => setFeedback({ tenantId, message })}
        />
      ) : null}
    </div>
  );
}
