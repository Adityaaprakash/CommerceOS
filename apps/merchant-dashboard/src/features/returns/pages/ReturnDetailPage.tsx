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
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import { getReturnDetail, listMerchantExchanges } from "../api/returns-api";
import {
  formatRequestedResolution,
  formatReturnReasonLabel,
  formatReturnTimestamp,
  formatShortId,
  getRemainingToInspectQty,
  getRemainingToReceiveQty,
  isUuidLike,
  parseRtoResolutionReference,
} from "../returns-format";
import { ReplacementExchangeDialog } from "../components/ReplacementExchangeDialog";
import { ReturnEvidenceSection } from "../components/ReturnEvidenceSection";
import { ReturnInspectionDialog } from "../components/ReturnInspectionDialog";
import { ReturnReceiptDialog } from "../components/ReturnReceiptDialog";
import { ReturnReviewDialog } from "../components/ReturnReviewDialog";
import { ExchangeStatusBadge, ReturnStatusBadge } from "../components/ReturnStatusBadges";

export function ReturnDetailPage() {
  const { returnId } = useParams<{ returnId: string }>();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canViewFinancialOrders = evaluator.hasPermission("ORDER_VIEW");
  const validId = isUuidLike(returnId);

  const [reviewAction, setReviewAction] = React.useState<"APPROVE" | "REJECT" | null>(null);
  const [receiptOpen, setReceiptOpen] = React.useState(false);
  const [inspectOpen, setInspectOpen] = React.useState(false);
  const [exchangeOpen, setExchangeOpen] = React.useState(false);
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

  const exchangesQuery = useQuery({
    queryKey: activeTenantId
      ? merchantQueryKeys.tenant(activeTenantId).exchanges()
      : ["merchant", "exchanges", "unselected"],
    queryFn: ({ signal }) => listMerchantExchanges(apiClient, signal),
    enabled: Boolean(activeTenantId && ret?.id && canViewFinancialOrders),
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
  const canReceiveReturn =
    (ret?.status === "APPROVED" || ret?.status === "IN_TRANSIT" || ret?.status === "RECEIVED") &&
    (ret?.items ?? []).some((item) => getRemainingToReceiveQty(item) > 0);
  const canInspectReturn =
    (ret?.status === "RECEIVED" || ret?.status === "INSPECTED") &&
    (ret?.items ?? []).some((item) => getRemainingToInspectQty(item) > 0);
  const linkedExchanges = (exchangesQuery.data ?? []).filter(
    (ex) => ex.returnRequestId === ret?.id,
  );
  const hasExchangeEligibleItems =
    ret?.requestedResolution === "EXCHANGE" &&
    (ret?.status === "RESOLUTION_PENDING" || ret?.status === "INSPECTED") &&
    (ret?.items ?? []).some((item) => {
      if ((item.inspectedQuantity ?? 0) < 1) return false;
      const alreadyHandled = linkedExchanges.some(
        (ex) =>
          ex.returnItemId === item.id &&
          (ex.status === "REPLACEMENT_CREATED" ||
            ex.status === "COMPLETED" ||
            ex.status === "STOCK_UNAVAILABLE_REFUND_FALLBACK"),
      );
      if (alreadyHandled) return false;
      const line = item.orderItemId ? orderLinesById.get(item.orderItemId) : undefined;
      return !line || (line.returnedQty ?? 0) > (line.replacementQty ?? 0);
    });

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
                if (canViewFinancialOrders && ret?.id) void exchangesQuery.refetch();
              }}
              disabled={
                returnQuery.isFetching || orderQuery.isFetching || exchangesQuery.isFetching
              }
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
          <span className="font-mono">{rtoRef.invoiceId}</span>). Returned units start in RECEIVED
          state and await inspection disposition before restock, quarantine, or financial
          settlement.
        </Alert>
      ) : null}

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <SurfaceCard
          title="Return summary & eligibility"
          description="Only REQUESTED returns can be approved or rejected. Approved or RTO returns move through physical receipt and inspection."
          headerAction={
            canReviewReturn || canReceiveReturn || canInspectReturn ? (
              <div className="flex flex-wrap gap-2">
                {canReviewReturn ? (
                  <PermissionGate anyOf={["ORDER_CANCEL_APPROVE"]}>
                    <Button size="sm" variant="primary" onClick={() => setReviewAction("APPROVE")}>
                      Approve return
                    </Button>
                    <Button size="sm" variant="outline" onClick={() => setReviewAction("REJECT")}>
                      Reject return
                    </Button>
                  </PermissionGate>
                ) : null}
                {canReceiveReturn ? (
                  <PermissionGate anyOf={["ORDER_FULFIL_SHIP"]}>
                    <Button size="sm" variant="primary" onClick={() => setReceiptOpen(true)}>
                      Record physical receipt
                    </Button>
                  </PermissionGate>
                ) : null}
                {canInspectReturn ? (
                  <PermissionGate anyOf={["INVENTORY_FULFILMENT_ADJUST"]}>
                    <Button size="sm" variant="primary" onClick={() => setInspectOpen(true)}>
                      Inspect & dispose
                    </Button>
                  </PermissionGate>
                ) : null}
              </div>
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

      {ret &&
      ret.status !== "REQUESTED" &&
      ret.status !== "REJECTED" &&
      ret.status !== "WITHDRAWN" ? (
        <SurfaceCard
          title="Resolution & replacement exchanges"
          description="Equal-price exchanges allocate fresh replacement inventory; refund obligations settle from the linked order refund ledger."
          headerAction={
            hasExchangeEligibleItems ? (
              <PermissionGate anyOf={["ORDER_CANCEL_APPROVE"]}>
                <Button size="sm" variant="primary" onClick={() => setExchangeOpen(true)}>
                  Create equal-price exchange
                </Button>
              </PermissionGate>
            ) : undefined
          }
        >
          {!canViewFinancialOrders ? (
            <p className="text-sm text-ink-muted">
              Exchange and financial resolution records require ORDER_VIEW permission. Fulfilment
              roles handle receipt and inspection intake only.
            </p>
          ) : exchangesQuery.isError ? (
            <ErrorState
              title="Could not load exchanges"
              description={getMerchantErrorMessage(exchangesQuery.error)}
              action={
                <Button variant="outline" size="sm" onClick={() => void exchangesQuery.refetch()}>
                  Retry
                </Button>
              }
            />
          ) : (
            <div className="space-y-4">
              {ret.status === "RESOLUTION_PENDING" && linkedExchanges.length === 0 ? (
                ret.requestedResolution === "EXCHANGE" ? (
                  <Alert tone="info" title="Ready for replacement exchange">
                    Inspection is complete. Create an equal-price replacement exchange to reserve
                    fresh inventory or trigger an automatic refund fallback if stock is unavailable.
                  </Alert>
                ) : (
                  <Alert tone="warning" title="Refund resolution pending">
                    Inspection disposition completed cleanly. Process this return refund from{" "}
                    {ret.orderId ? (
                      <Link to={`/orders/${ret.orderId}#refunds`} className="font-medium underline">
                        order refund operations
                      </Link>
                    ) : (
                      "the linked order"
                    )}
                    .
                  </Alert>
                )
              ) : null}

              {linkedExchanges.length === 0 && ret.status !== "RESOLUTION_PENDING" ? (
                <p className="text-sm text-ink-muted">
                  Complete physical receipt and inspection to unlock final return resolution.
                </p>
              ) : null}

              {linkedExchanges.length > 0 ? (
                <ul className="space-y-2.5">
                  {linkedExchanges.map((ex) => (
                    <li
                      key={ex.id}
                      className="flex flex-wrap items-center justify-between gap-2 rounded-[8px] border border-border bg-surface-subtle/40 px-4 py-3 text-sm"
                    >
                      <div className="space-y-1">
                        <div className="flex flex-wrap items-center gap-2">
                          <span className="font-mono text-xs font-semibold text-ink">
                            {formatShortId(ex.id)}
                          </span>
                          <ExchangeStatusBadge status={ex.status} />
                          <span className="text-xs text-ink-muted">Qty {ex.quantity ?? 0}</span>
                        </div>
                        {ex.fallbackReason ? (
                          <p className="text-xs text-ink-muted">{ex.fallbackReason}</p>
                        ) : null}
                      </div>
                      {ex.replacementOrderId ? (
                        <Button asChild variant="outline" size="sm">
                          <Link to={`/orders/${ex.replacementOrderId}`}>
                            Order{" "}
                            {ex.replacementOrderDisplayNumber ??
                              formatShortId(ex.replacementOrderId)}
                          </Link>
                        </Button>
                      ) : ex.refundFallbackPending ? (
                        ret.orderId ? (
                          <Button asChild variant="outline" size="sm">
                            <Link to={`/orders/${ret.orderId}#refunds`}>
                              Resolve fallback refund
                            </Link>
                          </Button>
                        ) : (
                          <Badge tone="warning">Refund fallback eligible</Badge>
                        )
                      ) : null}
                    </li>
                  ))}
                </ul>
              ) : null}
            </div>
          )}
        </SurfaceCard>
      ) : null}

      {activeTenantId && ret?.id ? (
        <ReturnEvidenceSection
          tenantId={activeTenantId}
          returnRequestId={ret.id}
          returnStatus={ret.status}
          evidence={ret.evidence ?? []}
        />
      ) : null}

      {activeTenantId ? (
        <>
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
          <ReturnReceiptDialog
            open={receiptOpen}
            returnRequest={ret ?? null}
            orderLinesById={orderLinesById}
            tenantId={activeTenantId}
            onClose={() => setReceiptOpen(false)}
            onCompleted={(updated) => {
              setReviewNotice(
                `Physical intake recorded cleanly — return ${formatShortId(updated.id)} is now ${updated.status ?? "RECEIVED"} (sellable stock unchanged until inspection).`,
              );
            }}
          />
          <ReturnInspectionDialog
            open={inspectOpen}
            returnRequest={ret ?? null}
            orderLinesById={orderLinesById}
            tenantId={activeTenantId}
            onClose={() => setInspectOpen(false)}
            onCompleted={(updated) => {
              setReviewNotice(
                `Inspection disposition recorded cleanly — return ${formatShortId(updated.id)} is now ${updated.status ?? "INSPECTED"}.`,
              );
            }}
          />
          <ReplacementExchangeDialog
            open={exchangeOpen}
            returnRequest={ret ?? null}
            order={order}
            orderLinesById={orderLinesById}
            tenantId={activeTenantId}
            onClose={() => setExchangeOpen(false)}
            onCompleted={(ex) => {
              setReviewNotice(
                ex.status === "STOCK_UNAVAILABLE_REFUND_FALLBACK"
                  ? `Replacement stock unavailable — refund fallback initiated (${ex.fallbackReason ?? "REFUND_FALLBACK_PENDING"}).`
                  : `Equal-price exchange created — zero-total replacement order ${ex.replacementOrderDisplayNumber ?? formatShortId(ex.replacementOrderId)} confirmed.`,
              );
            }}
          />
        </>
      ) : null}
    </div>
  );
}
