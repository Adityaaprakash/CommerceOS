import * as React from "react";
import { useQuery } from "@tanstack/react-query";
import { ArrowLeft, RefreshCw } from "lucide-react";
import { Link, useParams } from "react-router";
import type { MerchantOrderLineView } from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import {
  DataTableContainer,
  DataTableHeaderCell,
  QuantityCell,
} from "../../../components/tables/DataTable";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { getOrderDetail } from "../../orders/api/orders-api";
import { OrderStatusBadge, PaymentMethodBadge } from "../../orders/components/OrderStatusBadges";
import { formatOrderMoney } from "../../orders/order-format";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getReturnDetail } from "../api/returns-api";
import {
  formatRequestedResolution,
  formatReturnReasonLabel,
  formatReturnTimestamp,
  formatShortId,
  isUuidLike,
  parseRtoResolutionReference,
} from "../returns-format";
import { ReturnEvidenceSection } from "../components/ReturnEvidenceSection";
import { ReturnReviewDialog } from "../components/ReturnReviewDialog";
import { ReturnStatusBadge } from "../components/ReturnStatusBadges";

export function ReturnDetailPage() {
  const { returnId } = useParams<{ returnId: string }>();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId } = useMerchantWorkspace();
  const validId = isUuidLike(returnId);

  const [reviewAction, setReviewAction] = React.useState<"APPROVE" | "REJECT" | null>(null);
  const [reviewNotice, setReviewNotice] = React.useState<string | null>(null);

  const returnQuery = useQuery({
    queryKey:
      activeTenantId && validId
        ? merchantQueryKeys.tenant(activeTenantId).returnDetail(returnId)
        : ["merchant", "returns", "detail", "invalid"],
    queryFn: ({ signal }) => {
      if (!returnId) throw new Error("Missing return ID.");
      return getReturnDetail(apiClient, returnId, signal);
    },
    enabled: Boolean(activeTenantId && validId),
    retry: false,
  });

  const ret = returnQuery.data;
  const orderId = ret?.orderId;

  const orderQuery = useQuery({
    queryKey:
      activeTenantId && orderId
        ? merchantQueryKeys.tenant(activeTenantId).orderDetail(orderId)
        : ["merchant", "orders", "from-return", "pending"],
    queryFn: ({ signal }) => {
      if (!orderId) throw new Error("Missing order ID.");
      return getOrderDetail(apiClient, orderId, signal);
    },
    enabled: Boolean(activeTenantId && orderId),
    retry: false,
  });

  const order = orderQuery.data;
  const orderLinesById = React.useMemo(() => {
    const map = new Map<string, MerchantOrderLineView>();
    for (const line of order?.items ?? []) {
      if (line.itemId) map.set(line.itemId, line);
    }
    return map;
  }, [order?.items]);

  if (!validId) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="Return not found"
          breadcrumbs={[{ label: "Returns", to: "/returns" }, { label: "Invalid ID" }]}
        />
        <ErrorState
          title="Invalid return identifier"
          description="The requested return identifier is not a valid UUID."
          action={
            <Button asChild variant="primary" size="md">
              <Link to="/returns">Back to returns</Link>
            </Button>
          }
        />
      </div>
    );
  }

  if (returnQuery.isError) {
    const isNotFound =
      isMerchantApiError(returnQuery.error) && returnQuery.error.kind === "NOT_FOUND";
    return (
      <div className="space-y-6">
        <PageHeader
          title={isNotFound ? "Return not found" : "Unable to load return"}
          breadcrumbs={[{ label: "Returns", to: "/returns" }, { label: "Details" }]}
        />
        <ErrorState
          title={isNotFound ? "Return was not found in this workspace" : "Could not load return"}
          description={getMerchantErrorMessage(returnQuery.error)}
          action={
            <div className="flex flex-wrap gap-2">
              <Button asChild variant="outline" size="md">
                <Link to="/returns">Back to returns</Link>
              </Button>
              {!isNotFound ? (
                <Button variant="primary" size="md" onClick={() => void returnQuery.refetch()}>
                  Retry
                </Button>
              ) : null}
            </div>
          }
        />
      </div>
    );
  }

  const rtoRef = parseRtoResolutionReference(ret?.resolutionReference);
  const canReviewReturn = ret?.status === "REQUESTED";

  return (
    <div className="space-y-6">
      <PageHeader
        title={ret?.id ? `Return ${formatShortId(ret.id)}` : "Loading return…"}
        description={
          order?.orderNumber
            ? `Linked order ${order.orderNumber} · Requested ${formatReturnTimestamp(ret?.createdAt)}`
            : "Return eligibility review, item quantities, and malware-scanned evidence."
        }
        breadcrumbs={[
          { label: "Returns", to: "/returns" },
          { label: ret?.id ? formatShortId(ret.id) : "Detail" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline" size="md">
              <Link to="/returns">
                <ArrowLeft className="h-4 w-4" aria-hidden="true" />
                Back to returns
              </Link>
            </Button>
            {ret?.orderId ? (
              <Button asChild variant="outline" size="md">
                <Link to={`/orders/${ret.orderId}`}>
                  {order?.orderNumber ? `Order ${order.orderNumber}` : "View order"}
                </Link>
              </Button>
            ) : null}
            <Button
              variant="outline"
              size="md"
              onClick={() => {
                void returnQuery.refetch();
                if (orderId) void orderQuery.refetch();
              }}
              disabled={returnQuery.isFetching || orderQuery.isFetching}
            >
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
          </div>
        }
      />

      {reviewNotice ? (
        <Alert tone="info" title="Return decision recorded">
          {reviewNotice}
        </Alert>
      ) : null}

      {rtoRef ? (
        <Alert tone="info" title="RTO-originated return">
          Created automatically from physical Return-To-Origin receipt (Shipment{" "}
          <span className="font-mono">{rtoRef.shipmentId}</span>, Invoice{" "}
          <span className="font-mono">{rtoRef.invoiceId}</span>). Returned units await inspection
          before any restock/quarantine or financial reconciliation happens.
        </Alert>
      ) : null}

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <SurfaceCard
          title="Return summary & eligibility"
          description="Only REQUESTED returns can be approved or rejected. Approved returns move to physical receipt and inspection."
          headerAction={
            canReviewReturn ? (
              <PermissionGate anyOf={["ORDER_CANCEL_APPROVE"]}>
                <div className="flex flex-wrap gap-2">
                  <Button size="sm" variant="primary" onClick={() => setReviewAction("APPROVE")}>
                    Approve return
                  </Button>
                  <Button size="sm" variant="outline" onClick={() => setReviewAction("REJECT")}>
                    Reject return
                  </Button>
                </div>
              </PermissionGate>
            ) : undefined
          }
        >
          {returnQuery.isLoading || !ret ? (
            <p className="text-sm text-ink-muted">Loading return summary…</p>
          ) : (
            <dl className="space-y-3 text-sm">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <dt className="text-ink-muted">Status</dt>
                <dd className="flex flex-wrap items-center gap-1.5">
                  <ReturnStatusBadge status={ret.status} />
                  {rtoRef ? <Badge tone="info">RTO</Badge> : null}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Return ID</dt>
                <dd className="break-all font-mono text-xs text-ink">{ret.id}</dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Return reason</dt>
                <dd className="font-medium text-ink">{formatReturnReasonLabel(ret.reason)}</dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Requested resolution</dt>
                <dd className="font-medium text-ink">
                  {formatRequestedResolution(ret.requestedResolution)}
                </dd>
              </div>
              {ret.resolutionReference ? (
                <div className="flex flex-wrap justify-between gap-2">
                  <dt className="text-ink-muted">Resolution reference</dt>
                  <dd className="break-all font-mono text-xs text-ink">
                    {ret.resolutionReference}
                  </dd>
                </div>
              ) : null}
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Created (IST)</dt>
                <dd className="text-xs text-ink">{formatReturnTimestamp(ret.createdAt)}</dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Updated (IST)</dt>
                <dd className="text-xs text-ink">{formatReturnTimestamp(ret.updatedAt)}</dd>
              </div>
            </dl>
          )}
        </SurfaceCard>

        <SurfaceCard
          title="Order snapshot & policy context"
          description="Immutable order context retrieved directly from the workspace order ledger."
        >
          {orderQuery.isLoading || !order ? (
            <p className="text-sm text-ink-muted">Loading linked order context…</p>
          ) : (
            <dl className="space-y-3 text-sm">
              <div className="flex flex-wrap items-center justify-between gap-2">
                <dt className="text-ink-muted">Order #</dt>
                <dd>
                  {order.orderId ? (
                    <Link
                      to={`/orders/${order.orderId}`}
                      className="font-mono text-xs font-semibold text-ink underline-offset-4 hover:underline"
                    >
                      {order.orderNumber ?? order.orderId}
                    </Link>
                  ) : (
                    "—"
                  )}
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Order status</dt>
                <dd>
                  <OrderStatusBadge status={order.status} />
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Payment method</dt>
                <dd>
                  <PaymentMethodBadge method={order.paymentMethod} />
                </dd>
              </div>
              <div className="flex flex-wrap justify-between gap-2">
                <dt className="text-ink-muted">Order grand total</dt>
                <dd className="cos-tabular font-semibold text-ink">
                  {formatOrderMoney(order.grandTotalPaise ?? 0, order.currency ?? "INR")}
                </dd>
              </div>
              {order.policy?.supplyType ? (
                <div className="flex flex-wrap justify-between gap-2">
                  <dt className="text-ink-muted">Order-time tax supply</dt>
                  <dd className="text-ink">{order.policy.supplyType}</dd>
                </div>
              ) : null}
            </dl>
          )}
        </SurfaceCard>
      </div>

      <SurfaceCard
        title="Return line items"
        description="Line quantities stay capped to delivered quantities and honor historical customization restrictions."
      >
        <DataTableContainer caption="Return items and quantity states">
          <thead>
            <tr>
              <DataTableHeaderCell>Item</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Requested</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Approved</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Received</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Inspected</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Restock</DataTableHeaderCell>
              <DataTableHeaderCell align="right">Quarantine</DataTableHeaderCell>
            </tr>
          </thead>
          <tbody>
            {(ret?.items ?? []).map((item) => {
              const orderLine = item.orderItemId ? orderLinesById.get(item.orderItemId) : undefined;
              return (
                <tr key={item.id} className="border-b border-border last:border-b-0">
                  <td className="px-4 py-3 align-top">
                    <div className="space-y-1">
                      <p className="font-medium text-ink">{orderLine?.title ?? "Order item"}</p>
                      <p className="font-mono text-xs text-ink-muted">
                        {orderLine?.sku ?? item.orderItemId}
                        {orderLine?.optionSignature ? ` · ${orderLine.optionSignature}` : ""}
                      </p>
                      {(orderLine?.addons?.length ?? 0) > 0 ? (
                        <Badge tone="warning">Customized item — quarantine disposition only</Badge>
                      ) : null}
                    </div>
                  </td>
                  <td className="px-4 py-3 align-top text-right">
                    <QuantityCell value={item.requestedQuantity ?? 0} />
                  </td>
                  <td className="px-4 py-3 align-top text-right">
                    <QuantityCell value={item.approvedQuantity ?? 0} />
                  </td>
                  <td className="px-4 py-3 align-top text-right">
                    <QuantityCell value={item.receivedQuantity ?? 0} />
                  </td>
                  <td className="px-4 py-3 align-top text-right">
                    <QuantityCell value={item.inspectedQuantity ?? 0} />
                  </td>
                  <td className="px-4 py-3 align-top text-right">
                    <QuantityCell value={item.restockQuantity ?? 0} />
                  </td>
                  <td className="px-4 py-3 align-top text-right">
                    <QuantityCell value={item.quarantineQuantity ?? 0} />
                  </td>
                </tr>
              );
            })}
          </tbody>
        </DataTableContainer>
      </SurfaceCard>

      {activeTenantId && ret?.id ? (
        <ReturnEvidenceSection
          tenantId={activeTenantId}
          returnRequestId={ret.id}
          returnStatus={ret.status}
          evidence={ret.evidence ?? []}
        />
      ) : null}

      {activeTenantId ? (
        <ReturnReviewDialog
          open={Boolean(reviewAction)}
          returnRequest={ret ?? null}
          action={reviewAction ?? "APPROVE"}
          tenantId={activeTenantId}
          onClose={() => setReviewAction(null)}
          onCompleted={(updated) => {
            setReviewNotice(
              `Return ${formatShortId(updated.id)} transitioned to ${updated.status ?? "UPDATED"}.`,
            );
          }}
        />
      ) : null}
    </div>
  );
}
