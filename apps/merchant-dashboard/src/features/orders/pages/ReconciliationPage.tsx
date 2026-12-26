import { useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { RefreshCw } from "lucide-react";
import { Link } from "react-router";
import type { MerchantCodCollectionView } from "@commerceos/api-client";
import { Alert, Badge, Button, EmptyState, ErrorState, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  type CodCollectionStatusValue,
  listCodCollections,
  listRefundsAndExceptions,
} from "../api/orders-api";
import { CodCollectionDialog, CodReconciliationDialog } from "../components/CodActionDialogs";
import { CodStatusBadge } from "../components/OrderStatusBadges";
import { formatOrderMoney, formatOrderTimestamp, ORDER_PAGE_SIZE_OPTIONS } from "../order-format";

const COD_STATUS_FILTER_OPTIONS: readonly {
  readonly value: CodCollectionStatusValue;
  readonly label: string;
}[] = [
  { value: "DUE", label: "COD due" },
  { value: "COLLECTED", label: "Cash collected" },
  { value: "RECONCILED", label: "Reconciled" },
  { value: "FAILED", label: "Collection failed" },
  { value: "RETURNED", label: "Returned" },
];

type ActiveCodDialog =
  | { readonly kind: "collect"; readonly cod: MerchantCodCollectionView }
  | { readonly kind: "reconcile"; readonly cod: MerchantCodCollectionView }
  | null;

interface PaginationState {
  readonly scopeKey: string;
  readonly cursorStack: readonly (string | undefined)[];
}

export function ReconciliationPage() {
  const { apiClient } = useMerchantRuntime();
  const queryClient = useQueryClient();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canViewFinancials = evaluator.hasPermission("ORDER_VIEW");
  const canReconcileCod = evaluator.hasPermission("FINANCE_EXPORT");

  const [statusFilter, setStatusFilter] = useState<CodCollectionStatusValue | "">("");
  const [pageSize, setPageSize] = useState<number>(20);
  const [activeDialog, setActiveDialog] = useState<ActiveCodDialog>(null);
  const [banner, setBanner] = useState<string | null>(null);

  const scopeKey = `${tenantId}|${statusFilter}|${pageSize}`;
  const [pagination, setPagination] = useState<PaginationState>({
    scopeKey,
    cursorStack: [undefined],
  });
  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];

  const codQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).orders(),
      "cod-collections",
      { status: statusFilter || null, cursor: currentCursor ?? null, limit: pageSize },
    ] as const,
    queryFn: ({ signal }) =>
      listCodCollections(
        apiClient,
        {
          ...(statusFilter ? { status: statusFilter } : {}),
          ...(currentCursor ? { cursor: currentCursor } : {}),
          limit: pageSize,
        },
        signal,
      ),
    enabled: Boolean(tenantId && canViewFinancials),
    retry: false,
  });

  const refundsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).orders(), "refund-exceptions", 50] as const,
    queryFn: ({ signal }) => listRefundsAndExceptions(apiClient, 50, signal),
    enabled: Boolean(tenantId && canViewFinancials),
    retry: false,
  });

  async function refreshAfterMutation() {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).orders() }),
    ]);
  }

  function refreshAll() {
    if (!canViewFinancials) return;
    void codQuery.refetch();
    void refundsQuery.refetch();
  }

  const codItems = codQuery.data?.items ?? [];
  const refundItems = refundsQuery.data?.items ?? [];
  const invalidCursor =
    codQuery.isError &&
    isMerchantApiError(codQuery.error) &&
    (codQuery.error.kind === "VALIDATION" ||
      codQuery.error.code === "INVALID_CURSOR" ||
      codQuery.error.violations.some((v) => v.pointer.toLowerCase().includes("cursor")));

  return (
    <div className="space-y-6">
      <PageHeader
        title="COD & payment reconciliation"
        description={`Cash-on-delivery obligations and unresolved gateway refund/exception records for ${activeWorkspace?.name ?? "the active workspace"}.`}
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Orders", to: "/orders" },
          { label: "COD & reconciliation" },
        ]}
        actions={
          canViewFinancials ? (
            <Button
              variant="outline"
              onClick={refreshAll}
              loading={codQuery.isFetching || refundsQuery.isFetching}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
          ) : undefined
        }
      />

      <nav aria-label="Orders views" className="flex flex-wrap gap-2 border-b border-border pb-3">
        <Button asChild variant="ghost" size="sm">
          <Link to="/orders">Orders</Link>
        </Button>
        <Button variant="secondary" size="sm" aria-current="page">
          COD &amp; reconciliation
        </Button>
      </nav>

      {!canViewFinancials ? (
        <SurfaceCard title="Financial access restricted">
          <ErrorState
            title="Access restricted"
            description="COD collections and payment exception queues require ORDER_VIEW permission. Fulfilment roles cannot inspect financial ledgers."
            action={
              <Button asChild variant="outline">
                <Link to="/orders">Back to orders</Link>
              </Button>
            }
          />
        </SurfaceCard>
      ) : (
        <>
          {banner ? (
            <Alert
              tone="success"
              title="COD ledger updated"
              action={
                <Button variant="ghost" size="sm" onClick={() => setBanner(null)}>
                  Dismiss
                </Button>
              }
            >
              {banner}
            </Alert>
          ) : null}

          <SurfaceCard
            title="COD collections ledger"
            description="Cash collection requires ORDER_VIEW + step-up MFA. Remittance reconciliation requires FINANCE_EXPORT + step-up MFA. Delivery confirmation never marks COD collected or reconciled."
          >
            {codQuery.isError ? (
              invalidCursor ? (
                <ErrorState
                  title="Pagination cursor expired"
                  description="The saved page cursor no longer matches the active workspace or status filter."
                  action={
                    <Button
                      variant="outline"
                      onClick={() => setPagination({ scopeKey, cursorStack: [undefined] })}
                    >
                      Reset to first page
                    </Button>
                  }
                />
              ) : (
                <ErrorState
                  title="Unable to load COD collections"
                  description={getMerchantErrorMessage(codQuery.error)}
                  action={
                    <Button variant="outline" onClick={() => void codQuery.refetch()}>
                      Retry
                    </Button>
                  }
                />
              )
            ) : (
              <DataTableContainer
                caption={`COD collection obligations for ${activeWorkspace?.name ?? "active workspace"}`}
                toolbar={
                  <div className="flex flex-wrap items-center justify-between gap-3 border-b border-border px-4 py-3">
                    <div className="flex flex-wrap items-center gap-2">
                      <Select
                        aria-label="COD status filter"
                        className="w-full sm:w-48"
                        value={statusFilter}
                        onChange={(event) => {
                          const next = event.target.value as CodCollectionStatusValue | "";
                          setStatusFilter(next);
                          setPagination({
                            scopeKey: `${tenantId}|${next}|${pageSize}`,
                            cursorStack: [undefined],
                          });
                        }}
                      >
                        <option value="">All COD statuses</option>
                        {COD_STATUS_FILTER_OPTIONS.map((opt) => (
                          <option key={opt.value} value={opt.value}>
                            {opt.label}
                          </option>
                        ))}
                      </Select>
                      <Select
                        aria-label="COD rows per page"
                        className="w-full sm:w-36"
                        value={String(pageSize)}
                        onChange={(event) => {
                          const next = Number.parseInt(event.target.value, 10) || 20;
                          setPageSize(next);
                          setPagination({
                            scopeKey: `${tenantId}|${statusFilter}|${next}`,
                            cursorStack: [undefined],
                          });
                        }}
                      >
                        {ORDER_PAGE_SIZE_OPTIONS.map((size) => (
                          <option key={size} value={size}>
                            {size} per page
                          </option>
                        ))}
                      </Select>
                    </div>
                    {statusFilter ? (
                      <Button
                        variant="ghost"
                        size="sm"
                        onClick={() => {
                          setStatusFilter("");
                          setPagination({
                            scopeKey: `${tenantId}||${pageSize}`,
                            cursorStack: [undefined],
                          });
                        }}
                      >
                        Clear filter
                      </Button>
                    ) : null}
                  </div>
                }
                pagination={
                  codItems.length > 0 || cursorStack.length > 1
                    ? {
                        hasPrevious: cursorStack.length > 1 && !codQuery.isFetching,
                        hasNext: Boolean(codQuery.data?.hasMore) && !codQuery.isFetching,
                        onPrevious: () =>
                          setPagination({
                            scopeKey,
                            cursorStack:
                              cursorStack.length > 1 ? cursorStack.slice(0, -1) : [undefined],
                          }),
                        onNext: () => {
                          if (codQuery.data?.nextCursor) {
                            setPagination({
                              scopeKey,
                              cursorStack: [...cursorStack, codQuery.data.nextCursor],
                            });
                          }
                        },
                        pageLabel: `Page ${cursorStack.length} (${codItems.length} loaded)`,
                      }
                    : undefined
                }
              >
                <thead>
                  <tr>
                    <DataTableHeaderCell className="px-3">Order</DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Status</DataTableHeaderCell>
                    <DataTableHeaderCell align="right" className="px-3">
                      Expected
                    </DataTableHeaderCell>
                    <DataTableHeaderCell align="right" className="px-3">
                      Collected
                    </DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Source &amp; ref</DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Updated (IST)</DataTableHeaderCell>
                    <DataTableHeaderCell align="right" className="px-3">
                      Action
                    </DataTableHeaderCell>
                  </tr>
                </thead>
                {codQuery.isLoading || (codQuery.isFetching && codItems.length === 0) ? (
                  <DataTableLoadingRows columns={7} rows={4} />
                ) : codItems.length === 0 ? (
                  <tbody>
                    <tr>
                      <td colSpan={7} className="px-4 py-10">
                        <EmptyState
                          title={
                            statusFilter ? "No matching COD obligations" : "No COD obligations yet"
                          }
                          description={
                            statusFilter
                              ? "Change or clear the status filter to inspect other COD records."
                              : "Cash-on-delivery obligations appear here once customers place COD orders."
                          }
                        />
                      </td>
                    </tr>
                  </tbody>
                ) : (
                  <tbody>
                    {codItems.map((row) => (
                      <tr
                        key={row.codCollectionId ?? row.orderId}
                        className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                      >
                        <td className="whitespace-nowrap px-3 py-3 text-sm align-top">
                          {row.orderId ? (
                            <Link
                              to={`/orders/${encodeURIComponent(row.orderId)}`}
                              className="font-mono text-xs font-medium text-ink underline-offset-4 hover:underline"
                            >
                              {row.orderId.slice(0, 8)}…
                            </Link>
                          ) : (
                            "—"
                          )}
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-sm align-top">
                          <CodStatusBadge status={row.status} />
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink align-top">
                          {formatOrderMoney(row.expectedAmountPaise, row.currency ?? "INR")}
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink-muted align-top">
                          {formatOrderMoney(row.collectedAmountPaise ?? 0, row.currency ?? "INR")}
                        </td>
                        <td className="px-3 py-3 text-xs text-ink-muted align-top">
                          <div className="space-y-0.5">
                            {row.collectionSource ? (
                              <p className="text-ink">
                                {row.collectionSource.replaceAll("_", " ")}
                              </p>
                            ) : (
                              <p>—</p>
                            )}
                            {row.remittanceRef ? (
                              <p className="font-mono">UTR: {row.remittanceRef}</p>
                            ) : row.collectionEvidence ? (
                              <p className="max-w-[16rem] truncate" title={row.collectionEvidence}>
                                {row.collectionEvidence}
                              </p>
                            ) : null}
                          </div>
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted align-top">
                          {formatOrderTimestamp(row.updatedAt ?? row.createdAt).replace(
                            / IST$/,
                            "",
                          )}
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-right text-sm align-top">
                          <div className="flex justify-end gap-1.5">
                            {row.status === "DUE" && row.orderId ? (
                              <Button
                                size="sm"
                                onClick={() => setActiveDialog({ kind: "collect", cod: row })}
                              >
                                Collect
                              </Button>
                            ) : null}
                            {row.status === "COLLECTED" && row.orderId && canReconcileCod ? (
                              <Button
                                size="sm"
                                onClick={() => setActiveDialog({ kind: "reconcile", cod: row })}
                              >
                                Reconcile
                              </Button>
                            ) : null}
                            {row.orderId ? (
                              <Button asChild variant="outline" size="sm">
                                <Link to={`/orders/${encodeURIComponent(row.orderId)}`}>View</Link>
                              </Button>
                            ) : null}
                          </div>
                        </td>
                      </tr>
                    ))}
                  </tbody>
                )}
              </DataTableContainer>
            )}
          </SurfaceCard>

          <SurfaceCard
            title="Payment & refund exception queue"
            description="Unresolved automatic gateway refunds and pending financial exceptions reported by the backend reconciliation engine."
          >
            <Alert tone="info" title="Automated worker reconciliation" className="mb-4">
              Pending captures and automatic gateway refunds are reconciled by the background worker
              with fenced provider leases. There is no manual fake-capture trigger. Manual prepaid
              and COD refunds and credit notes are managed inside each order&apos;s Refunds &amp;
              Credit Notes section; payment gateway credentials live in Phase 9G.
            </Alert>
            {refundsQuery.isError ? (
              <ErrorState
                title="Unable to load payment exceptions"
                description={getMerchantErrorMessage(refundsQuery.error)}
                action={
                  <Button variant="outline" onClick={() => void refundsQuery.refetch()}>
                    Retry
                  </Button>
                }
              />
            ) : !refundsQuery.isLoading && refundItems.length === 0 ? (
              <EmptyState
                title="No unresolved payment exceptions"
                description="All tenant captures and automatic exception refunds are currently clear."
              />
            ) : (
              <DataTableContainer
                caption={`Payment and refund exceptions for ${activeWorkspace?.name ?? "active workspace"}`}
              >
                <thead>
                  <tr>
                    <DataTableHeaderCell className="px-3">Order</DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Status &amp; stage</DataTableHeaderCell>
                    <DataTableHeaderCell align="right" className="px-3">
                      Amount
                    </DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Reason &amp; ref</DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Attempts</DataTableHeaderCell>
                    <DataTableHeaderCell className="px-3">Last checked</DataTableHeaderCell>
                  </tr>
                </thead>
                {refundsQuery.isLoading ? (
                  <DataTableLoadingRows columns={6} rows={3} />
                ) : (
                  <tbody>
                    {refundItems.map((ref) => (
                      <tr
                        key={ref.refundId}
                        className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                      >
                        <td className="whitespace-nowrap px-3 py-3 text-sm align-top">
                          {ref.orderId ? (
                            <Link
                              to={`/orders/${encodeURIComponent(ref.orderId)}`}
                              className="font-mono text-xs font-medium text-ink underline-offset-4 hover:underline"
                            >
                              {ref.orderId.slice(0, 8)}…
                            </Link>
                          ) : (
                            "—"
                          )}
                        </td>
                        <td className="px-3 py-3 text-xs align-top">
                          <div className="flex flex-wrap items-center gap-1.5">
                            <Badge tone={ref.status === "SUCCEEDED" ? "success" : "warning"}>
                              {ref.status ?? "REFUND"}
                            </Badge>
                            {ref.executionStage ? (
                              <Badge tone="neutral">
                                {ref.executionStage.replaceAll("_", " ")}
                              </Badge>
                            ) : null}
                            {ref.exceptionRequired ? <Badge tone="danger">Exception</Badge> : null}
                            {ref.outcomeUncertainty && ref.outcomeUncertainty !== "NONE" ? (
                              <Badge tone="warning">
                                {ref.outcomeUncertainty.replaceAll("_", " ")}
                              </Badge>
                            ) : null}
                          </div>
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] font-semibold tabular-nums text-ink align-top">
                          {formatOrderMoney(ref.amountPaise, ref.currency ?? "INR")}
                        </td>
                        <td className="px-3 py-3 text-xs text-ink-muted align-top">
                          <div className="space-y-0.5 max-w-[18rem]">
                            <p className="text-ink">
                              {ref.reason ?? ref.reasonCode ?? "Financial exception"}
                            </p>
                            {ref.providerPaymentId ? (
                              <p className="font-mono">Pay: {ref.providerPaymentId}</p>
                            ) : null}
                            {ref.providerRefundId ? (
                              <p className="font-mono">Ref: {ref.providerRefundId}</p>
                            ) : null}
                            {ref.lastError ? <p className="text-danger">{ref.lastError}</p> : null}
                          </div>
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 font-mono text-xs text-ink-muted align-top">
                          {ref.attempts ?? 0}/{ref.maxAttempts ?? 0}
                        </td>
                        <td className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted align-top">
                          {formatOrderTimestamp(ref.lastReconciledAt ?? ref.updatedAt)}
                        </td>
                      </tr>
                    ))}
                  </tbody>
                )}
              </DataTableContainer>
            )}
          </SurfaceCard>
        </>
      )}

      {activeDialog?.kind === "collect" && activeDialog.cod.orderId ? (
        <CodCollectionDialog
          orderId={activeDialog.cod.orderId}
          cod={activeDialog.cod}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setBanner(message)}
        />
      ) : null}

      {activeDialog?.kind === "reconcile" && activeDialog.cod.orderId ? (
        <CodReconciliationDialog
          orderId={activeDialog.cod.orderId}
          cod={activeDialog.cod}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setBanner(message)}
        />
      ) : null}
    </div>
  );
}
