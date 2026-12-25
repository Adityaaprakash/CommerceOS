import { useEffect, useMemo, useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { AlertTriangle, RefreshCw } from "lucide-react";
import { Link, useLocation, useSearchParams } from "react-router";
import type { MerchantOrderSummaryView } from "@commerceos/api-client";
import { Alert, Badge, Button, EmptyState, ErrorState, Input, Select } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { formatMinorInr } from "../../catalog/validation/catalog-money";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { listOrders, type OrderPaymentMethodValue, type OrderStatusValue } from "../api/orders-api";
import { OrderStatusBadge, PaymentMethodBadge } from "../components/OrderStatusBadges";
import {
  buildOrderDateBounds,
  formatOrderTimestamp,
  formatOwnershipLabel,
  isOrderStatusFilter,
  isPaymentMethodFilter,
  ORDER_PAGE_SIZE_OPTIONS,
  ORDER_STATUS_OPTIONS,
  PAYMENT_METHOD_OPTIONS,
  validateOrderSearchPrefix,
} from "../order-format";

interface PaginationState {
  readonly scopeKey: string;
  readonly cursorStack: readonly (string | undefined)[];
}

function toPageSize(raw: string | null): number {
  if (!raw) return 20;
  const parsed = Number.parseInt(raw, 10);
  return (ORDER_PAGE_SIZE_OPTIONS as readonly number[]).includes(parsed) ? parsed : 20;
}

function buildSanitizedOrderSearch(search: string): string {
  const input = new URLSearchParams(search);
  const out = new URLSearchParams();
  const q = input.get("q")?.trim();
  if (q && validateOrderSearchPrefix(q).ok) out.set("q", q);
  const status = input.get("status");
  if (isOrderStatusFilter(status)) out.set("status", status);
  const paymentMethod = input.get("paymentMethod");
  if (isPaymentMethodFilter(paymentMethod)) out.set("paymentMethod", paymentMethod);
  const from = input.get("from")?.trim() ?? "";
  const to = input.get("to")?.trim() ?? "";
  if (buildOrderDateBounds(from, to).ok) {
    if (from) out.set("from", from);
    if (to) out.set("to", to);
  }
  const limit = toPageSize(input.get("limit"));
  if (limit !== 20) out.set("limit", String(limit));
  const encoded = out.toString();
  return encoded ? `?${encoded}` : "";
}

function OrderRow({
  order,
  returnSearch,
}: {
  readonly order: MerchantOrderSummaryView;
  readonly returnSearch: string;
}) {
  const orderId = order.orderId ?? "";
  const orderHref = orderId ? `/orders/${encodeURIComponent(orderId)}` : "/orders";
  const orderNumber = order.orderNumber || "Order";
  const isInvalidCurrency = order.currency && order.currency !== "INR";

  const formatMoney = (paise: number | undefined): string => {
    if (typeof paise !== "number" || !Number.isSafeInteger(paise)) return "—";
    return isInvalidCurrency ? `${paise} (${order.currency})` : formatMinorInr(paise);
  };

  return (
    <tr className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60">
      <td className="whitespace-nowrap px-3 py-3 text-sm align-top">
        <div className="space-y-1">
          {orderId ? (
            <Link
              to={orderHref}
              state={{ orderReturnSearch: returnSearch }}
              className="whitespace-nowrap font-mono text-[13px] font-medium text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
            >
              {orderNumber}
            </Link>
          ) : (
            <span className="whitespace-nowrap font-mono text-[13px] font-medium text-ink">
              {orderNumber}
            </span>
          )}
          <div className="flex flex-wrap items-center gap-1.5">
            {order.exceptionFlag ? (
              <Badge tone="danger">
                <AlertTriangle className="mr-1 h-3 w-3" aria-hidden="true" />
                Exception
              </Badge>
            ) : null}
            {order.historicalCustomerExcluded ? (
              <Badge tone="neutral">Customer anonymized</Badge>
            ) : null}
          </div>
        </div>
      </td>
      <td
        className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted align-top"
        title={formatOrderTimestamp(order.createdAt)}
      >
        {formatOrderTimestamp(order.createdAt).replace(/ IST$/, "")}
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-xs text-ink-muted align-top">
        {formatOwnershipLabel(order.ownershipType)}
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-sm align-top">
        <OrderStatusBadge status={order.status} />
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-sm align-top">
        <PaymentMethodBadge method={order.paymentMethod} />
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink-muted align-top">
        {formatMoney(order.subtotalPaise)}
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink-muted align-top">
        {typeof order.discountPaise === "number" && order.discountPaise > 0
          ? `−${formatMoney(order.discountPaise)}`
          : formatMoney(order.discountPaise ?? 0)}
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] tabular-nums text-ink-muted align-top">
        {formatMoney(order.taxPaise)}
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-right font-mono text-[13px] font-semibold tabular-nums text-ink align-top">
        {formatMoney(order.grandTotalPaise)}
      </td>
      <td className="whitespace-nowrap px-3 py-3 text-right text-sm align-top">
        {orderId ? (
          <Button asChild variant="outline" size="sm">
            <Link to={orderHref} state={{ orderReturnSearch: returnSearch }}>
              View
            </Link>
          </Button>
        ) : null}
      </td>
    </tr>
  );
}

export function OrdersPage() {
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const location = useLocation();
  const [searchParams, setSearchParams] = useSearchParams();
  const tenantId = activeTenantId ?? "";
  const canViewFinancials = createPermissionEvaluator(
    activeWorkspace,
    workspaceStatus === "ready",
  ).hasPermission("ORDER_VIEW");

  const urlQ = searchParams.get("q") ?? "";
  const urlStatus = searchParams.get("status");
  const statusFilter: OrderStatusValue | undefined = isOrderStatusFilter(urlStatus)
    ? urlStatus
    : undefined;
  const urlPaymentMethod = searchParams.get("paymentMethod");
  const paymentMethodFilter: OrderPaymentMethodValue | undefined = isPaymentMethodFilter(
    urlPaymentMethod,
  )
    ? urlPaymentMethod
    : undefined;
  const fromDate = searchParams.get("from") ?? "";
  const toDate = searchParams.get("to") ?? "";
  const pageSize = toPageSize(searchParams.get("limit"));

  const [searchDraft, setSearchDraft] = useState(urlQ);
  const [prevUrlQ, setPrevUrlQ] = useState(urlQ);
  if (prevUrlQ !== urlQ) {
    setPrevUrlQ(urlQ);
    setSearchDraft(urlQ);
  }

  const searchValidation = useMemo(() => validateOrderSearchPrefix(urlQ), [urlQ]);
  const draftValidation = useMemo(() => validateOrderSearchPrefix(searchDraft), [searchDraft]);
  const dateValidation = useMemo(() => buildOrderDateBounds(fromDate, toDate), [fromDate, toDate]);

  const scopeKey = `${tenantId}|${urlQ}|${statusFilter ?? ""}|${paymentMethodFilter ?? ""}|${fromDate}|${toDate}|${pageSize}`;
  const [pagination, setPagination] = useState<PaginationState>({
    scopeKey,
    cursorStack: [undefined],
  });
  const cursorStack = pagination.scopeKey === scopeKey ? pagination.cursorStack : [undefined];
  const currentCursor = cursorStack[cursorStack.length - 1];

  const canFetch = Boolean(tenantId) && searchValidation.ok && dateValidation.ok;

  const ordersQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).orders(),
      "list",
      {
        q: searchValidation.ok ? (searchValidation.value ?? null) : null,
        status: statusFilter ?? null,
        paymentMethod: paymentMethodFilter ?? null,
        from: dateValidation.ok ? (dateValidation.from ?? null) : null,
        to: dateValidation.ok ? (dateValidation.to ?? null) : null,
        cursor: currentCursor ?? null,
        limit: pageSize,
      },
    ] as const,
    queryFn: ({ signal }) =>
      listOrders(
        apiClient,
        {
          q: searchValidation.ok ? searchValidation.value : undefined,
          status: statusFilter,
          paymentMethod: paymentMethodFilter,
          from: dateValidation.ok ? dateValidation.from : undefined,
          to: dateValidation.ok ? dateValidation.to : undefined,
          cursor: currentCursor,
          limit: pageSize,
        },
        signal,
      ),
    enabled: canFetch,
    retry: false,
  });

  function applyFilters(next: {
    readonly q?: string;
    readonly status?: string;
    readonly paymentMethod?: string;
    readonly from?: string;
    readonly to?: string;
    readonly limit?: number;
  }) {
    const qVal = next.q !== undefined ? next.q.trim() : urlQ.trim();
    const statusVal = next.status !== undefined ? next.status : (statusFilter ?? "");
    const methodVal =
      next.paymentMethod !== undefined ? next.paymentMethod : (paymentMethodFilter ?? "");
    const fromVal = next.from !== undefined ? next.from : fromDate;
    const toVal = next.to !== undefined ? next.to : toDate;
    const limitVal = next.limit !== undefined ? next.limit : pageSize;

    const params = new URLSearchParams();
    if (qVal) params.set("q", qVal);
    if (statusVal) params.set("status", statusVal);
    if (methodVal) params.set("paymentMethod", methodVal);
    if (fromVal) params.set("from", fromVal);
    if (toVal) params.set("to", toVal);
    if (limitVal !== 20) params.set("limit", String(limitVal));
    setSearchParams(params, { replace: true });
    setPagination({
      scopeKey: `${tenantId}|${qVal}|${statusVal}|${methodVal}|${fromVal}|${toVal}|${limitVal}`,
      cursorStack: [undefined],
    });
  }

  // Debounce order-number prefix search into URL & query parameters
  useEffect(() => {
    const trimmed = searchDraft.trim();
    if (trimmed === urlQ.trim()) return;
    if (!validateOrderSearchPrefix(trimmed).ok) return;
    const timer = window.setTimeout(() => {
      applyFilters({ q: trimmed });
    }, 300);
    return () => window.clearTimeout(timer);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [searchDraft, urlQ, tenantId, statusFilter, paymentMethodFilter, fromDate, toDate, pageSize]);

  function clearAllFilters() {
    setSearchDraft("");
    setSearchParams(new URLSearchParams(), { replace: true });
    setPagination({
      scopeKey: `${tenantId}||||||20`,
      cursorStack: [undefined],
    });
  }

  const items = ordersQuery.data?.items ?? [];
  const hasFilters = Boolean(
    urlQ.trim() || statusFilter || paymentMethodFilter || fromDate || toDate,
  );
  const returnSearch = buildSanitizedOrderSearch(location.search);

  const invalidCursor =
    ordersQuery.isError &&
    isMerchantApiError(ordersQuery.error) &&
    (ordersQuery.error.kind === "VALIDATION" ||
      ordersQuery.error.code === "INVALID_CURSOR" ||
      ordersQuery.error.violations.some((v) => v.pointer.toLowerCase().includes("cursor")));

  return (
    <div className="space-y-6">
      <PageHeader
        title="Orders"
        description={`Authoritative commercial orders for ${activeWorkspace?.name ?? "the active workspace"}. Order status is independent of payment capture, COD collection, and shipment progress.`}
        breadcrumbs={[{ label: "Overview", to: "/" }, { label: "Orders" }]}
        actions={
          <Button
            variant="outline"
            onClick={() => void ordersQuery.refetch()}
            loading={ordersQuery.isFetching}
          >
            <RefreshCw className="h-4 w-4" aria-hidden="true" />
            Refresh
          </Button>
        }
      />

      {canViewFinancials ? (
        <nav aria-label="Orders views" className="flex flex-wrap gap-2 border-b border-border pb-3">
          <Button variant="secondary" size="sm" aria-current="page">
            Orders
          </Button>
          <Button asChild variant="ghost" size="sm">
            <Link to="/orders/reconciliation">COD &amp; reconciliation</Link>
          </Button>
        </nav>
      ) : null}

      <SurfaceCard
        title="Order queue"
        description="Newest orders first. Server-side search filters strictly by order-number prefix (no customer PII in query parameters). Open an order for payment capture, COD collection, shipments, and invoices."
      >
        {!searchValidation.ok || !draftValidation.ok ? (
          <Alert tone="warning" title="Invalid order number prefix" className="mb-4">
            {!draftValidation.ok
              ? draftValidation.error
              : !searchValidation.ok
                ? searchValidation.error
                : ""}
          </Alert>
        ) : null}
        {!dateValidation.ok ? (
          <Alert tone="warning" title="Invalid date range" className="mb-4">
            {dateValidation.error}
          </Alert>
        ) : null}
        {ordersQuery.isError ? (
          invalidCursor ? (
            <ErrorState
              title="Pagination cursor expired"
              description="The saved page cursor no longer matches the active workspace or filters."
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
              title="Unable to load orders"
              description={getMerchantErrorMessage(ordersQuery.error)}
              action={
                <Button variant="outline" onClick={() => void ordersQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          )
        ) : (
          <DataTableContainer
            caption={`Orders for ${activeWorkspace?.name ?? "active workspace"}`}
            toolbar={
              <div className="space-y-3 border-b border-border px-4 py-3">
                <DataTableToolbar
                  className="border-b-0 px-0 py-0"
                  searchValue={searchDraft}
                  onSearchChange={setSearchDraft}
                  searchLabel="Search by order number prefix"
                  searchPlaceholder="Order number prefix (e.g. KR-2026)…"
                  filterSlot={
                    <>
                      <Select
                        aria-label="Order status"
                        className="w-full sm:w-44"
                        value={statusFilter ?? ""}
                        onChange={(event) => applyFilters({ status: event.target.value })}
                      >
                        <option value="">All order statuses</option>
                        {ORDER_STATUS_OPTIONS.map((opt) => (
                          <option key={opt.value} value={opt.value}>
                            {opt.label}
                          </option>
                        ))}
                      </Select>
                      <Select
                        aria-label="Payment method"
                        className="w-full sm:w-52"
                        value={paymentMethodFilter ?? ""}
                        onChange={(event) => applyFilters({ paymentMethod: event.target.value })}
                      >
                        <option value="">All payment methods</option>
                        {PAYMENT_METHOD_OPTIONS.map((opt) => (
                          <option key={opt.value} value={opt.value}>
                            {opt.label}
                          </option>
                        ))}
                      </Select>
                      <Select
                        aria-label="Rows per page"
                        className="w-full sm:w-32"
                        value={String(pageSize)}
                        onChange={(event) =>
                          applyFilters({ limit: toPageSize(event.target.value) })
                        }
                      >
                        {ORDER_PAGE_SIZE_OPTIONS.map((size) => (
                          <option key={size} value={size}>
                            {size} per page
                          </option>
                        ))}
                      </Select>
                    </>
                  }
                  actionSlot={
                    hasFilters ? (
                      <Button variant="ghost" size="sm" onClick={clearAllFilters}>
                        Clear filters
                      </Button>
                    ) : null
                  }
                />
                <div className="flex flex-wrap items-end gap-3">
                  <div className="flex flex-col gap-1">
                    <label
                      htmlFor="orders-from-date"
                      className="text-xs font-medium text-ink-muted"
                    >
                      From date (IST)
                    </label>
                    <Input
                      id="orders-from-date"
                      type="date"
                      className="min-h-10 w-full sm:w-40"
                      value={fromDate}
                      onChange={(event) => applyFilters({ from: event.target.value })}
                    />
                  </div>
                  <div className="flex flex-col gap-1">
                    <label htmlFor="orders-to-date" className="text-xs font-medium text-ink-muted">
                      To date (IST)
                    </label>
                    <Input
                      id="orders-to-date"
                      type="date"
                      className="min-h-10 w-full sm:w-40"
                      value={toDate}
                      onChange={(event) => applyFilters({ to: event.target.value })}
                    />
                  </div>
                  <p className="text-xs text-ink-muted">
                    Showing order-level totals only. Payment capture, COD collection, and shipment
                    statuses are tracked independently on each order detail view.
                  </p>
                </div>
              </div>
            }
            pagination={
              items.length > 0 || cursorStack.length > 1
                ? {
                    hasPrevious: cursorStack.length > 1 && !ordersQuery.isFetching,
                    hasNext: Boolean(ordersQuery.data?.hasMore) && !ordersQuery.isFetching,
                    onPrevious: () =>
                      setPagination({
                        scopeKey,
                        cursorStack:
                          cursorStack.length > 1 ? cursorStack.slice(0, -1) : [undefined],
                      }),
                    onNext: () => {
                      if (ordersQuery.data?.nextCursor) {
                        setPagination({
                          scopeKey,
                          cursorStack: [...cursorStack, ordersQuery.data.nextCursor],
                        });
                      }
                    },
                    pageLabel: `Page ${cursorStack.length} (${items.length} loaded)`,
                  }
                : undefined
            }
          >
            <thead>
              <tr>
                <DataTableHeaderCell className="px-3">Order</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Created (IST)</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Checkout</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Order status</DataTableHeaderCell>
                <DataTableHeaderCell className="px-3">Method</DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Subtotal
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Discount
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Tax
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Grand total
                </DataTableHeaderCell>
                <DataTableHeaderCell align="right" className="px-3">
                  Action
                </DataTableHeaderCell>
              </tr>
            </thead>
            {ordersQuery.isLoading || (ordersQuery.isFetching && items.length === 0) ? (
              <DataTableLoadingRows columns={10} rows={5} />
            ) : items.length === 0 ? (
              <tbody>
                <tr>
                  <td colSpan={10} className="px-4 py-10">
                    <EmptyState
                      title={
                        cursorStack.length > 1
                          ? "No remaining orders on this page"
                          : hasFilters
                            ? "No matching orders"
                            : "No orders yet"
                      }
                      description={
                        cursorStack.length > 1
                          ? "Recent changes reduced the available results for this cursor."
                          : hasFilters
                            ? "Adjust or clear the order-number prefix, status, payment method, or date filters."
                            : "Orders placed on this storefront will appear here automatically."
                      }
                      action={
                        cursorStack.length > 1 ? (
                          <Button
                            variant="outline"
                            size="sm"
                            onClick={() => setPagination({ scopeKey, cursorStack: [undefined] })}
                          >
                            Reset to first page
                          </Button>
                        ) : hasFilters ? (
                          <Button variant="ghost" size="sm" onClick={clearAllFilters}>
                            Clear filters
                          </Button>
                        ) : null
                      }
                    />
                  </td>
                </tr>
              </tbody>
            ) : (
              <tbody>
                {items.map((order) => (
                  <OrderRow
                    key={order.orderId ?? order.orderNumber}
                    order={order}
                    returnSearch={returnSearch}
                  />
                ))}
              </tbody>
            )}
          </DataTableContainer>
        )}
      </SurfaceCard>
    </div>
  );
}
