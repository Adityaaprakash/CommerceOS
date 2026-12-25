import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { ArrowLeft, RefreshCw } from "lucide-react";
import { Link, useParams } from "react-router";
import { Alert, Badge, Button, ErrorState, Select } from "@commerceos/ui";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableEmptyRow,
  DataTableHeaderCell,
  DataTableLoadingRows,
  DataTableToolbar,
  MoneyCell,
} from "../../../components/tables/DataTable";
import { OrderStatusBadge, PaymentMethodBadge } from "../../orders/components/OrderStatusBadges";
import {
  formatOrderTimestamp,
  formatOwnershipLabel,
  ORDER_PAGE_SIZE_OPTIONS,
} from "../../orders/order-format";
import { listOrders } from "../../orders/api/orders-api";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { getCustomerDetail } from "../api/customers-api";
import { formatCustomerTimestamp, isCustomerAnonymized, isUuidLike } from "../customer-format";
import { CustomerStatusBadge } from "../components/CustomerStatusBadges";

function isInvalidCursorError(err: unknown): boolean {
  return (
    isMerchantApiError(err) &&
    (err.kind === "VALIDATION" ||
      err.code === "INVALID_CURSOR" ||
      err.violations.some((v) => v.pointer.toLowerCase().includes("cursor")))
  );
}

export function CustomerDetailPage() {
  const { customerId } = useParams<{ customerId: string }>();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canViewOrders = evaluator.hasAllPermissions(["CUSTOMER_VIEW", "ORDER_VIEW"]);

  const [orderLimit, setOrderLimit] = React.useState<number>(10);
  const [orderCursorStack, setOrderCursorStack] = React.useState<string[]>([]);
  const currentOrderCursor = orderCursorStack[orderCursorStack.length - 1];

  const validId = isUuidLike(customerId);

  const detailQuery = useQuery({
    queryKey:
      activeTenantId && validId
        ? merchantQueryKeys.tenant(activeTenantId).customerDetail(customerId)
        : ["merchant", "customers", "detail", "invalid"],
    queryFn: ({ signal }) => {
      if (!activeTenantId || !customerId) {
        throw new Error("Missing tenant or customer identifier.");
      }
      return getCustomerDetail(apiClient, customerId, signal);
    },
    enabled: Boolean(activeTenantId && validId),
    retry: false,
  });

  const customer = detailQuery.data;
  const anonymized = isCustomerAnonymized(customer);

  const ordersQuery = useQuery({
    queryKey:
      activeTenantId && validId
        ? [
            ...merchantQueryKeys.tenant(activeTenantId).customerOrders(customerId),
            { cursor: currentOrderCursor ?? null, limit: orderLimit },
          ]
        : ["merchant", "customers", "orders", "disabled"],
    queryFn: ({ signal }) => {
      if (!activeTenantId || !customerId) {
        return Promise.resolve({ items: [], hasMore: false });
      }
      return listOrders(
        apiClient,
        {
          customerId,
          cursor: currentOrderCursor,
          limit: orderLimit,
        },
        signal,
      );
    },
    enabled: Boolean(activeTenantId && validId && canViewOrders && customer),
    retry: false,
  });

  if (!validId) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="Customer not found"
          breadcrumbs={[{ label: "Customers", to: "/customers" }, { label: "Invalid ID" }]}
        />
        <ErrorState
          title="Invalid customer identifier"
          description="The requested customer identifier is not a valid UUID."
          action={
            <Button asChild variant="primary" size="md">
              <Link to="/customers">Back to customers</Link>
            </Button>
          }
        />
      </div>
    );
  }

  if (detailQuery.isError) {
    const isNotFound =
      isMerchantApiError(detailQuery.error) && detailQuery.error.kind === "NOT_FOUND";
    return (
      <div className="space-y-6">
        <PageHeader
          title={isNotFound ? "Customer not found" : "Unable to load customer"}
          breadcrumbs={[{ label: "Customers", to: "/customers" }, { label: "Details" }]}
        />
        <ErrorState
          title={
            isNotFound
              ? "Customer was not found in this workspace"
              : "Could not load customer profile"
          }
          description={getMerchantErrorMessage(detailQuery.error)}
          action={
            <div className="flex flex-wrap gap-2">
              <Button asChild variant="outline" size="md">
                <Link to="/customers">Back to customers</Link>
              </Button>
              {!isNotFound ? (
                <Button variant="primary" size="md" onClick={() => void detailQuery.refetch()}>
                  Retry
                </Button>
              ) : null}
            </div>
          }
        />
      </div>
    );
  }

  const orderItems = ordersQuery.data?.items ?? [];
  const ordersHasMore = Boolean(ordersQuery.data?.hasMore && ordersQuery.data?.nextCursor);
  const ordersHasPrevious = orderCursorStack.length > 0;
  const orderCursorInvalid = ordersQuery.isError && isInvalidCursorError(ordersQuery.error);

  return (
    <div className="space-y-6">
      <PageHeader
        title={customer?.displayName ?? (detailQuery.isLoading ? "Loading customer…" : "Customer")}
        description="Operational customer summary and privacy-aware order history. Delivery street addresses remain hidden on customer endpoints."
        breadcrumbs={[
          { label: "Customers", to: "/customers" },
          { label: customer?.displayName ?? "Profile" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline" size="md">
              <Link to="/customers">
                <ArrowLeft className="h-4 w-4" aria-hidden="true" />
                Back to customers
              </Link>
            </Button>
            <Button
              variant="outline"
              size="md"
              onClick={() => {
                void detailQuery.refetch();
                if (canViewOrders) void ordersQuery.refetch();
              }}
              disabled={detailQuery.isFetching || ordersQuery.isFetching}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
          </div>
        }
      />

      {anonymized ? (
        <Alert tone="info" title="Customer anonymized under DPDP erasure">
          Personal identifiers (name, email, phone, marketing preferences, and saved addresses) were
          scrubbed
          {customer?.anonymizedAt ? ` on ${formatCustomerTimestamp(customer.anonymizedAt)}` : ""}.
          Shopper sessions are revoked and historical order links were detached so archived tax and
          financial snapshots cannot be re-associated with this erased profile.
        </Alert>
      ) : null}

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <SurfaceCard
          title="Profile & contact authorization"
          description="Unmasked contact details appear only to authorized workspace roles for non-anonymized accounts."
        >
          {detailQuery.isLoading || !customer ? (
            <div className="space-y-2 text-sm text-ink-muted">Loading customer summary…</div>
          ) : (
            <dl className="space-y-3 text-sm">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <dt className="text-ink-muted">Status</dt>
                <dd className="flex flex-wrap items-center gap-1.5">
                  <CustomerStatusBadge status={customer.status} />
                  {anonymized && customer.status !== "ANONYMIZED" ? (
                    <Badge tone="neutral">Anonymized</Badge>
                  ) : null}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Customer ID</dt>
                <dd className="break-all font-mono text-xs text-ink">{customer.id}</dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Normalized email</dt>
                <dd className="break-all font-mono text-xs text-ink">
                  {anonymized ? "Erased (DPDP)" : (customer.normalizedEmail ?? "—")}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Phone</dt>
                <dd className="font-mono text-xs text-ink">
                  {anonymized ? "Erased (DPDP)" : (customer.phone ?? "—")}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Email verification</dt>
                <dd>
                  {anonymized ? (
                    <Badge tone="neutral">Cleared</Badge>
                  ) : customer.emailVerified ? (
                    <Badge tone="success">Verified</Badge>
                  ) : (
                    <Badge tone="warning">Unverified</Badge>
                  )}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Marketing consent</dt>
                <dd className="text-ink">
                  {anonymized
                    ? "Erased (false)"
                    : customer.marketingConsent
                      ? "Opted in"
                      : "Not opted in"}
                </dd>
              </div>
            </dl>
          )}
        </SurfaceCard>

        <SurfaceCard
          title="Address count & account lifecycle"
          description="Registered account boundary. Guest orders appear exclusively in Orders until explicitly linked by the shopper."
        >
          {detailQuery.isLoading || !customer ? (
            <div className="space-y-2 text-sm text-ink-muted">Loading lifecycle details…</div>
          ) : (
            <div className="space-y-3">
              <dl className="space-y-3 text-sm">
                <div className="flex flex-wrap justify-between gap-2">
                  <dt className="text-ink-muted">Saved address count</dt>
                  <dd className="cos-tabular font-medium text-ink">
                    {customer.savedAddressCount ?? 0}
                  </dd>
                </div>
                <div className="flex flex-wrap justify-between gap-2">
                  <dt className="text-ink-muted">Record version</dt>
                  <dd className="cos-tabular font-mono text-xs text-ink">
                    {customer.version !== undefined ? `v${customer.version}` : "—"}
                  </dd>
                </div>
                <div className="flex flex-wrap justify-between gap-2">
                  <dt className="text-ink-muted">Created (IST)</dt>
                  <dd className="text-xs text-ink">
                    {formatCustomerTimestamp(customer.createdAt)}
                  </dd>
                </div>
                <div className="flex flex-wrap justify-between gap-2">
                  <dt className="text-ink-muted">Updated (IST)</dt>
                  <dd className="text-xs text-ink">
                    {formatCustomerTimestamp(customer.updatedAt)}
                  </dd>
                </div>
                {customer.anonymizedAt ? (
                  <div className="flex flex-wrap justify-between gap-2">
                    <dt className="text-ink-muted">Anonymized (IST)</dt>
                    <dd className="text-xs text-ink">
                      {formatCustomerTimestamp(customer.anonymizedAt)}
                    </dd>
                  </div>
                ) : null}
              </dl>
              <p className="rounded-[6px] border border-border bg-surface-subtle px-3 py-2 text-xs text-ink-muted">
                Saved delivery addresses remain shopper-private; merchant inspection shows address
                snapshots per order on individual order pages.
              </p>
            </div>
          )}
        </SurfaceCard>
      </div>

      <PermissionGate
        allOf={["CUSTOMER_VIEW", "ORDER_VIEW"]}
        fallback={
          <SurfaceCard title="Linked order history">
            <p className="text-sm text-ink-muted">
              Viewing linked customer orders requires both CUSTOMER_VIEW and ORDER_VIEW permissions.
            </p>
          </SurfaceCard>
        }
      >
        <SurfaceCard
          title="Linked order history"
          description="Authoritative cursor-paginated orders directly linked to this customer account ID."
        >
          <div className="space-y-4">
            {ordersQuery.isError ? (
              orderCursorInvalid ? (
                <ErrorState
                  title="Order history cursor expired"
                  description="Your current order history pagination cursor is no longer valid."
                  action={
                    <Button
                      variant="primary"
                      size="md"
                      onClick={() => {
                        setOrderCursorStack([]);
                        void ordersQuery.refetch();
                      }}
                    >
                      Reset to first page
                    </Button>
                  }
                />
              ) : (
                <ErrorState
                  title="Could not load linked orders"
                  description={getMerchantErrorMessage(ordersQuery.error)}
                  action={
                    <Button variant="primary" size="md" onClick={() => void ordersQuery.refetch()}>
                      Retry
                    </Button>
                  }
                />
              )
            ) : null}

            <DataTableContainer
              caption="Customer linked order history"
              toolbar={
                <DataTableToolbar
                  filterSlot={
                    <Select
                      aria-label="Customer order history rows per page"
                      value={String(orderLimit)}
                      onChange={(event) => {
                        setOrderLimit(Number(event.target.value));
                        setOrderCursorStack([]);
                      }}
                      className="min-h-10 w-full sm:w-auto"
                    >
                      {ORDER_PAGE_SIZE_OPTIONS.map((opt) => (
                        <option key={opt} value={String(opt)}>
                          {opt} per page
                        </option>
                      ))}
                    </Select>
                  }
                />
              }
              pagination={{
                hasPrevious: ordersHasPrevious,
                hasNext: ordersHasMore,
                pageLabel: `Page ${orderCursorStack.length + 1} (${orderItems.length} loaded)`,
                onPrevious: () => setOrderCursorStack((prev) => prev.slice(0, -1)),
                onNext: () => {
                  const next = ordersQuery.data?.nextCursor;
                  if (next) setOrderCursorStack((prev) => [...prev, next]);
                },
              }}
            >
              <thead>
                <tr>
                  <DataTableHeaderCell>Order #</DataTableHeaderCell>
                  <DataTableHeaderCell>Status</DataTableHeaderCell>
                  <DataTableHeaderCell>Payment</DataTableHeaderCell>
                  <DataTableHeaderCell>Ownership</DataTableHeaderCell>
                  <DataTableHeaderCell align="right">Total</DataTableHeaderCell>
                  <DataTableHeaderCell>Created (IST)</DataTableHeaderCell>
                </tr>
              </thead>
              {ordersQuery.isLoading ? (
                <DataTableLoadingRows columns={6} rows={3} />
              ) : orderItems.length === 0 ? (
                <DataTableEmptyRow
                  colSpan={6}
                  title={
                    anonymized
                      ? "Historical order links removed on erasure"
                      : "No orders placed by this customer yet"
                  }
                  description={
                    anonymized
                      ? "DPDP anonymization clears customer_id on archived orders so erased customer records cannot be linked to past purchases."
                      : "Orders placed while signed into this shopper account appear here. Guest orders are listed separately under Orders."
                  }
                />
              ) : (
                <tbody>
                  {orderItems.map((order) => (
                    <tr
                      key={order.orderId}
                      className="border-b border-border last:border-b-0 hover:bg-surface-subtle/60"
                    >
                      <td className="px-4 py-3 align-top">
                        {order.orderId ? (
                          <Link
                            to={`/orders/${order.orderId}`}
                            className="font-mono text-xs font-semibold text-ink underline-offset-4 hover:underline focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-focus"
                          >
                            {order.orderNumber ?? order.orderId}
                          </Link>
                        ) : (
                          <span className="font-mono text-xs text-ink">
                            {order.orderNumber ?? "—"}
                          </span>
                        )}
                      </td>
                      <td className="px-4 py-3 align-top">
                        <OrderStatusBadge status={order.status} />
                      </td>
                      <td className="px-4 py-3 align-top">
                        <PaymentMethodBadge method={order.paymentMethod} />
                      </td>
                      <td className="px-4 py-3 align-top text-xs text-ink-muted">
                        {formatOwnershipLabel(order.ownershipType)}
                      </td>
                      <td className="px-4 py-3 align-top text-right">
                        <MoneyCell amountMinor={order.grandTotalPaise ?? 0} />
                      </td>
                      <td className="px-4 py-3 align-top whitespace-nowrap text-xs text-ink-muted">
                        {formatOrderTimestamp(order.createdAt)}
                      </td>
                    </tr>
                  ))}
                </tbody>
              )}
            </DataTableContainer>
          </div>
        </SurfaceCard>
      </PermissionGate>
    </div>
  );
}
