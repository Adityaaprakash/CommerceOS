import * as React from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { ReturnResponse } from "@commerceos/api-client";
import { Badge, Button, ErrorState, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listReturns } from "../api/returns-api";
import {
  formatRequestedResolution,
  formatReturnReasonLabel,
  formatReturnTimestamp,
  formatShortId,
  isRtoReturn,
  RETURN_PAGE_SIZE_OPTIONS,
  RETURN_STATUS_OPTIONS,
  type ReturnStatusValue,
} from "../returns-format";
import { ReturnStatusBadge } from "../components/ReturnStatusBadges";

function sumQty(
  ret: ReturnResponse,
  field: "requestedQuantity" | "approvedQuantity" | "receivedQuantity" | "inspectedQuantity",
): number {
  return (ret.items ?? []).reduce((sum, item) => sum + (item[field] ?? 0), 0);
}

function summarizeEvidence(ret: ReturnResponse): string {
  const list = ret.evidence ?? [];
  if (list.length === 0) return "None";
  const approved = list.filter((e) => e.status === "APPROVED").length;
  const pending = list.filter((e) => e.status === "PENDING_SCAN").length;
  const rejected = list.filter((e) => e.status === "REJECTED").length;
  const parts: string[] = [];
  if (approved > 0) parts.push(`${approved} clean`);
  if (pending > 0) parts.push(`${pending} scanning`);
  if (rejected > 0) parts.push(`${rejected} rejected`);
  return parts.join(", ") || `${list.length} files`;
}

export function ReturnsPage() {
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const { activeTenantId } = useMerchantWorkspace();

  const [statusFilter, setStatusFilter] = React.useState<ReturnStatusValue | "">("");
  const [originFilter, setOriginFilter] = React.useState<"" | "CUSTOMER" | "RTO">("");
  const [searchQuery, setSearchQuery] = React.useState("");
  const [pageSize, setPageSize] = React.useState<number>(20);
  const [pageIndex, setPageIndex] = React.useState(0);

  const returnsQuery = useQuery({
    queryKey: activeTenantId
      ? merchantQueryKeys.tenant(activeTenantId).returns()
      : ["merchant", "returns", "unselected"],
    queryFn: ({ signal }) => {
      if (!activeTenantId) return Promise.resolve([]);
      return listReturns(apiClient, {}, signal);
    },
    enabled: Boolean(activeTenantId),
    retry: false,
  });

  const filtered = React.useMemo(() => {
    const all = returnsQuery.data ?? [];
    const trimmed = searchQuery.trim().toLowerCase();
    return all.filter((ret) => {
      if (statusFilter && ret.status !== statusFilter) return false;
      const rto = isRtoReturn(ret);
      if (originFilter === "RTO" && !rto) return false;
      if (originFilter === "CUSTOMER" && rto) return false;
      if (trimmed) {
        const haystack = [ret.id, ret.orderId, ret.resolutionReference]
          .filter(Boolean)
          .join(" ")
          .toLowerCase();
        if (!haystack.includes(trimmed)) return false;
      }
      return true;
    });
  }, [returnsQuery.data, statusFilter, originFilter, searchQuery]);

  const totalPages = Math.max(1, Math.ceil(filtered.length / pageSize));
  const safePageIndex = Math.min(pageIndex, totalPages - 1);
  const pageItems = filtered.slice(safePageIndex * pageSize, (safePageIndex + 1) * pageSize);
  const isFiltered = Boolean(statusFilter || originFilter || searchQuery.trim());

  function resetFilters() {
    setStatusFilter("");
    setOriginFilter("");
    setSearchQuery("");
    setPageIndex(0);
  }

  return (
    <div className="space-y-6">
      <PageHeader
        title="Returns"
        description="Customer return requests, RTO-originated returns, malware-scanned evidence status, and approval review."
        actions={
          <Button
            variant="outline"
            size="md"
            onClick={() => {
              if (!activeTenantId) return;
              void queryClient.invalidateQueries({
                queryKey: merchantQueryKeys.tenant(activeTenantId).returns(),
              });
            }}
            disabled={returnsQuery.isFetching}
          >
            <RefreshCw className="h-4 w-4" aria-hidden="true" />
            Refresh
          </Button>
        }
      />

      <SurfaceCard
        title="Return requests"
        description="Workspace returns ordered newest first. Filter by status, customer vs RTO origin, or return/order UUID. Select a return row to review evidence and decide eligibility."
      >
        <div className="space-y-4">
          {returnsQuery.isError ? (
            <ErrorState
              title="Could not load returns"
              description={getMerchantErrorMessage(returnsQuery.error)}
              action={
                <Button variant="primary" size="md" onClick={() => void returnsQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          ) : null}

          <DataTableContainer
            caption="Tenant return requests"
            toolbar={
              <DataTableToolbar
                searchValue={searchQuery}
                onSearchChange={(val) => {
                  setSearchQuery(val);
                  setPageIndex(0);
                }}
                searchPlaceholder="Filter by return or order ID…"
                searchLabel="Filter returns by return ID, order ID, or RTO reference"
                filterSlot={
                  <>
                    <Select
                      aria-label="Return status"
                      value={statusFilter}
                      onChange={(e) => {
                        setStatusFilter(e.target.value as ReturnStatusValue | "");
                        setPageIndex(0);
                      }}
                      className="min-h-10 w-full sm:w-auto"
                    >
                      <option value="">All statuses</option>
                      {RETURN_STATUS_OPTIONS.map((opt) => (
                        <option key={opt.value} value={opt.value}>
                          {opt.label}
                        </option>
                      ))}
                    </Select>
                    <Select
                      aria-label="Return origin"
                      value={originFilter}
                      onChange={(e) => {
                        setOriginFilter(e.target.value as "" | "CUSTOMER" | "RTO");
                        setPageIndex(0);
                      }}
                      className="min-h-10 w-full sm:w-auto"
                    >
                      <option value="">All origins</option>
                      <option value="CUSTOMER">Customer return</option>
                      <option value="RTO">RTO-originated</option>
                    </Select>
                    <Select
                      aria-label="Return rows per page"
                      value={String(pageSize)}
                      onChange={(e) => {
                        setPageSize(Number(e.target.value));
                        setPageIndex(0);
                      }}
                      className="min-h-10 w-full sm:w-auto"
                    >
                      {RETURN_PAGE_SIZE_OPTIONS.map((opt) => (
                        <option key={opt} value={String(opt)}>
                          {opt} per page
                        </option>
                      ))}
                    </Select>
                  </>
                }
                actionSlot={
                  isFiltered ? (
                    <Button variant="outline" size="sm" onClick={resetFilters}>
                      Clear filters
                    </Button>
                  ) : undefined
                }
              />
            }
            pagination={{
              hasPrevious: safePageIndex > 0,
              hasNext: safePageIndex + 1 < totalPages,
              pageLabel: `Page ${safePageIndex + 1} of ${totalPages} (${filtered.length} matching)`,
              onPrevious: () => setPageIndex((p) => Math.max(0, p - 1)),
              onNext: () => setPageIndex((p) => Math.min(totalPages - 1, p + 1)),
            }}
          >
            <thead>
              <tr>
                <DataTableHeaderCell>Return</DataTableHeaderCell>
                <DataTableHeaderCell>Order</DataTableHeaderCell>
                <DataTableHeaderCell>Reason & resolution</DataTableHeaderCell>
                <DataTableHeaderCell>Quantities</DataTableHeaderCell>
                <DataTableHeaderCell>Evidence</DataTableHeaderCell>
                <DataTableHeaderCell>Status</DataTableHeaderCell>
                <DataTableHeaderCell>Updated (IST)</DataTableHeaderCell>
                <DataTableHeaderCell align="right">Details</DataTableHeaderCell>
              </tr>
            </thead>
            {returnsQuery.isLoading ? (
              <DataTableLoadingRows columns={8} rows={5} />
            ) : pageItems.length === 0 ? (
              <DataTableEmptyRow
                colSpan={8}
                title={isFiltered ? "No matching returns" : "No returns recorded yet"}
                description={
                  isFiltered
                    ? "Try clearing status, origin, or ID filters."
                    : "Customer-submitted returns on delivered orders and merchant-recorded RTO physical receipts appear here."
                }
              />
            ) : (
              <tbody>
                {pageItems.map((ret) => {
                  const rto = isRtoReturn(ret);
                  return (
                    <tr
                      key={ret.id}
                      className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                    >
                      <td className="px-4 py-3 align-top">
                        <div className="space-y-1">
                          <div className="flex flex-wrap items-center gap-1.5">
                            {ret.id ? (
                              <Link
                                to={`/returns/${ret.id}`}
                                className="font-mono text-xs font-semibold text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                              >
                                {formatShortId(ret.id)}
                              </Link>
                            ) : (
                              <span className="font-mono text-xs">—</span>
                            )}
                            {rto ? <Badge tone="info">RTO</Badge> : null}
                          </div>
                          {ret.resolutionReference ? (
                            <p className="max-w-[180px] truncate font-mono text-[11px] text-ink-muted">
                              {ret.resolutionReference}
                            </p>
                          ) : null}
                        </div>
                      </td>
                      <td className="px-4 py-3 align-top">
                        {ret.orderId ? (
                          <Link
                            to={`/orders/${ret.orderId}`}
                            className="font-mono text-xs text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                          >
                            {formatShortId(ret.orderId)}
                          </Link>
                        ) : (
                          "—"
                        )}
                      </td>
                      <td className="px-4 py-3 align-top text-xs">
                        <p className="font-medium text-ink">
                          {formatReturnReasonLabel(ret.reason)}
                        </p>
                        <p className="text-ink-muted">
                          {formatRequestedResolution(ret.requestedResolution)}
                        </p>
                      </td>
                      <td className="px-4 py-3 align-top text-xs text-ink-muted cos-tabular">
                        <p>
                          Req {sumQty(ret, "requestedQuantity")} · Appr{" "}
                          {sumQty(ret, "approvedQuantity")}
                        </p>
                        <p>
                          Recv {sumQty(ret, "receivedQuantity")} · Insp{" "}
                          {sumQty(ret, "inspectedQuantity")}
                        </p>
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap text-xs text-ink-muted">
                        {summarizeEvidence(ret)}
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap">
                        <ReturnStatusBadge status={ret.status} />
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap text-xs text-ink-muted">
                        {formatReturnTimestamp(ret.updatedAt ?? ret.createdAt)}
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap text-right">
                        {ret.id ? (
                          <Link
                            to={`/returns/${ret.id}`}
                            className="inline-flex min-h-8 whitespace-nowrap items-center rounded-[4px] border border-border px-2.5 text-xs font-medium text-ink hover:bg-surface-subtle focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                          >
                            View return
                          </Link>
                        ) : null}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            )}
          </DataTableContainer>
        </div>
      </SurfaceCard>
    </div>
  );
}
