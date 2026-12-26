import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import { ChevronDown, ChevronUp, ExternalLink, PackagePlus } from "lucide-react";
import type {
  MerchantCodCollectionView,
  MerchantOrderDetailResponse,
  MerchantOrderLineView,
  OrderPaymentSummaryResponse,
  ShipmentResponse,
  ShippingConnectionView,
} from "@commerceos/api-client";
import { Alert, Badge, Button, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { PermissionGate } from "../../permissions/PermissionGuards";
import { listShipmentTracking } from "../api/orders-api";
import {
  computeCommittedQtyByOrderItem,
  computeEligibleToShipQty,
  formatOrderMoney,
  formatOrderTimestamp,
  getSafeTrackingHref,
} from "../order-format";
import {
  CodStatusBadge,
  OrderStatusBadge,
  PaymentStatusBadge,
  ShipmentStatusBadge,
} from "./OrderStatusBadges";
import { ShippingConnectionBanner } from "./ShippingConnectionBanner";

function ShipmentTrackingEvents({
  tenantId,
  orderId,
  shipmentId,
}: {
  readonly tenantId: string;
  readonly orderId: string;
  readonly shipmentId: string;
}) {
  const { apiClient } = useMerchantRuntime();
  const trackingQuery = useQuery({
    queryKey: [
      ...merchantQueryKeys.tenant(tenantId).orderDetail(orderId),
      "shipments",
      shipmentId,
      "tracking",
    ] as const,
    queryFn: ({ signal }) => listShipmentTracking(apiClient, shipmentId, signal),
    enabled: Boolean(tenantId && shipmentId),
    retry: false,
  });

  if (trackingQuery.isLoading) {
    return (
      <div className="mt-3 space-y-2">
        <Skeleton className="h-4 w-2/3" />
        <Skeleton className="h-4 w-1/2" />
      </div>
    );
  }
  if (trackingQuery.isError) {
    return (
      <Alert tone="warning" title="Unable to load tracking events" className="mt-3">
        {getMerchantErrorMessage(trackingQuery.error)}
      </Alert>
    );
  }
  const events = trackingQuery.data?.events ?? [];
  if (events.length === 0) {
    return (
      <p className="mt-3 text-xs text-ink-muted">No tracking events recorded for this shipment.</p>
    );
  }
  return (
    <ol className="mt-3 space-y-2 border-l-2 border-border pl-3 text-xs">
      {events.map((ev, idx) => (
        <li key={ev.id ?? `ev-${idx}`} className="space-y-0.5">
          <div className="flex flex-wrap items-center gap-2">
            <ShipmentStatusBadge status={ev.mappedState} />
            {ev.source ? <Badge tone="neutral">{ev.source.replaceAll("_", " ")}</Badge> : null}
            <span className="text-ink-muted">{formatOrderTimestamp(ev.occurredAt)}</span>
          </div>
          {ev.activitySummary ? <p className="text-ink">{ev.activitySummary}</p> : null}
          {ev.providerRawStatus ? (
            <p className="font-mono text-ink-muted">Provider: {ev.providerRawStatus}</p>
          ) : null}
        </li>
      ))}
    </ol>
  );
}

function ShipmentCard({
  tenantId,
  orderId,
  shipment,
  orderItemsById,
  onPack,
  onDispatch,
  onDeliver,
  onShiprocket,
  onManualFallback,
  onException,
  onRto,
}: {
  readonly tenantId: string;
  readonly orderId: string;
  readonly shipment: ShipmentResponse;
  readonly orderItemsById: ReadonlyMap<string, MerchantOrderLineView>;
  readonly onPack?: (shipment: ShipmentResponse) => void;
  readonly onDispatch?: (shipment: ShipmentResponse) => void;
  readonly onDeliver?: (shipment: ShipmentResponse) => void;
  readonly onShiprocket?: (shipment: ShipmentResponse) => void;
  readonly onManualFallback?: (shipment: ShipmentResponse) => void;
  readonly onException?: (shipment: ShipmentResponse) => void;
  readonly onRto?: (shipment: ShipmentResponse, target: "RTO" | "RETURNED_TO_ORIGIN") => void;
}) {
  const [expanded, setExpanded] = useState(false);
  const trackingHref = getSafeTrackingHref(shipment.trackingUrl);

  return (
    <li className="rounded-[8px] border border-border bg-surface p-4 space-y-3">
      <div className="flex flex-wrap items-start justify-between gap-2">
        <div className="space-y-1">
          <div className="flex flex-wrap items-center gap-2">
            <ShipmentStatusBadge status={shipment.state} />
            {shipment.provider ? (
              <Badge tone="neutral">{shipment.provider}</Badge>
            ) : (
              <Badge tone="neutral">Manual</Badge>
            )}
            {shipment.manualFallback ? <Badge tone="warning">Manual fallback</Badge> : null}
            {shipment.invoiceNumber ? (
              <Badge tone="info">Invoice {shipment.invoiceNumber}</Badge>
            ) : null}
          </div>
          <p className="text-xs text-ink-muted">
            Carrier: <span className="font-medium text-ink">{shipment.carrier ?? "—"}</span>
            {shipment.trackingNumber ? (
              <>
                {" · "}AWB:{" "}
                <span className="font-mono font-medium text-ink">{shipment.trackingNumber}</span>
              </>
            ) : null}
          </p>
          {shipment.providerShipmentId || shipment.providerOrderId || shipment.providerRawStatus ? (
            <p className="text-xs text-ink-muted">
              {shipment.providerShipmentId ? (
                <span>
                  SR ID: <span className="font-mono text-ink">{shipment.providerShipmentId}</span>
                </span>
              ) : null}
              {shipment.pickupTokenNumber ? (
                <span>
                  {shipment.providerShipmentId ? " · " : ""}Pickup:{" "}
                  <span className="font-mono text-ink">{shipment.pickupTokenNumber}</span>
                </span>
              ) : null}
              {shipment.providerRawStatus ? (
                <span>
                  {shipment.providerShipmentId || shipment.pickupTokenNumber ? " · " : ""}
                  Provider status:{" "}
                  <span className="font-mono text-ink">{shipment.providerRawStatus}</span>
                </span>
              ) : null}
            </p>
          ) : null}
        </div>
        <div className="text-right text-xs text-ink-muted space-y-0.5">
          {shipment.packedAt ? <p>Packed: {formatOrderTimestamp(shipment.packedAt)}</p> : null}
          {shipment.shippedAt ? (
            <p>Dispatched: {formatOrderTimestamp(shipment.shippedAt)}</p>
          ) : null}
          {shipment.deliveredAt ? (
            <p>Delivered: {formatOrderTimestamp(shipment.deliveredAt)}</p>
          ) : null}
        </div>
      </div>

      <ul className="space-y-1 text-xs text-ink-muted">
        {(shipment.items ?? []).map((si) => {
          const line = si.orderItemId ? orderItemsById.get(si.orderItemId) : undefined;
          return (
            <li key={si.id ?? si.orderItemId} className="flex justify-between gap-2">
              <span className="text-ink">
                {line?.title ?? "Order item"}{" "}
                <span className="font-mono text-ink-muted">({line?.sku ?? si.orderItemId})</span>
              </span>
              <span className="font-mono tabular-nums text-ink">Qty {si.quantity ?? 0}</span>
            </li>
          );
        })}
      </ul>

      {shipment.state === "RETURNED_TO_ORIGIN" ? (
        <p className="rounded-[6px] border border-border bg-surface-subtle/60 px-3 py-2 text-xs text-ink-muted">
          Physical RTO received — handed off for Phase 7C return inspection (no blind restock, no
          automatic refund, COD remains independent). Inspect it from the linked return below.
        </p>
      ) : null}

      <div className="flex flex-wrap items-center gap-2 pt-1">
        <PermissionGate anyOf={["ORDER_FULFIL_SHIP"]}>
          {(shipment.state === "DRAFT" || shipment.state === "PACKED") &&
          !shipment.manualFallback &&
          onShiprocket ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => onShiprocket(shipment)}
            >
              Shiprocket actions
            </Button>
          ) : null}
          {(shipment.state === "DRAFT" || shipment.state === "PACKED") &&
          !shipment.manualFallback &&
          onManualFallback ? (
            <Button
              type="button"
              variant="ghost"
              size="sm"
              onClick={() => onManualFallback(shipment)}
            >
              Manual fallback
            </Button>
          ) : null}
          {shipment.state === "DRAFT" && onPack ? (
            <Button type="button" size="sm" onClick={() => onPack(shipment)}>
              Pack shipment
            </Button>
          ) : null}
          {shipment.state === "PACKED" && onDispatch ? (
            <Button type="button" size="sm" onClick={() => onDispatch(shipment)}>
              Dispatch shipment
            </Button>
          ) : null}
          {shipment.state === "SHIPPED" && onException ? (
            <Button type="button" variant="outline" size="sm" onClick={() => onException(shipment)}>
              Record exception
            </Button>
          ) : null}
          {(shipment.state === "SHIPPED" || shipment.state === "DELIVERY_EXCEPTION") && onRto ? (
            <Button
              type="button"
              variant="outline"
              size="sm"
              onClick={() => onRto(shipment, "RTO")}
            >
              Initiate RTO
            </Button>
          ) : null}
          {shipment.state === "RTO" && onRto ? (
            <Button type="button" size="sm" onClick={() => onRto(shipment, "RETURNED_TO_ORIGIN")}>
              Confirm RTO receipt
            </Button>
          ) : null}
          {(shipment.state === "SHIPPED" || shipment.state === "DELIVERY_EXCEPTION") &&
          onDeliver ? (
            <Button type="button" variant="outline" size="sm" onClick={() => onDeliver(shipment)}>
              Mark delivered
            </Button>
          ) : null}
        </PermissionGate>
        {trackingHref ? (
          <Button asChild variant="outline" size="sm">
            <a href={trackingHref} target="_blank" rel="noopener noreferrer">
              Open carrier tracking
              <ExternalLink className="h-3.5 w-3.5" aria-hidden="true" />
            </a>
          </Button>
        ) : null}
        {shipment.id ? (
          <Button
            type="button"
            variant="ghost"
            size="sm"
            aria-expanded={expanded}
            onClick={() => setExpanded((prev) => !prev)}
          >
            {expanded ? (
              <ChevronUp className="h-4 w-4" aria-hidden="true" />
            ) : (
              <ChevronDown className="h-4 w-4" aria-hidden="true" />
            )}
            {expanded ? "Hide tracking events" : "View tracking events"}
          </Button>
        ) : null}
      </div>

      {expanded && shipment.id ? (
        <ShipmentTrackingEvents tenantId={tenantId} orderId={orderId} shipmentId={shipment.id} />
      ) : null}
    </li>
  );
}

export function OrderLifecyclesSection({
  tenantId,
  order,
  canViewFinancials,
  canReconcileCod = false,
  canViewFulfilment,
  canManageIntegrations = false,
  shippingConnections = [],
  shippingConnectionsLoading = false,
  shippingConnectionsError = false,
  paymentSummary,
  paymentLoading,
  paymentError,
  codCollection,
  codLoading,
  codError,
  shipments,
  shipmentsLoading,
  shipmentsError,
  onCreateShipment,
  onPackShipment,
  onDispatchShipment,
  onDeliverShipment,
  onShiprocketShipment,
  onManualFallback,
  onShipmentException,
  onShipmentRto,
  onRecordCodCollection,
  onReconcileCodCollection,
}: {
  readonly tenantId: string;
  readonly order: MerchantOrderDetailResponse;
  readonly canViewFinancials: boolean;
  readonly canReconcileCod?: boolean;
  readonly canViewFulfilment: boolean;
  readonly canManageIntegrations?: boolean;
  readonly shippingConnections?: readonly ShippingConnectionView[];
  readonly shippingConnectionsLoading?: boolean;
  readonly shippingConnectionsError?: boolean;
  readonly paymentSummary: OrderPaymentSummaryResponse | undefined;
  readonly paymentLoading: boolean;
  readonly paymentError: unknown;
  readonly codCollection: MerchantCodCollectionView | null | undefined;
  readonly codLoading: boolean;
  readonly codError: unknown;
  readonly shipments: readonly ShipmentResponse[];
  readonly shipmentsLoading: boolean;
  readonly shipmentsError: unknown;
  readonly onCreateShipment?: () => void;
  readonly onPackShipment?: (shipment: ShipmentResponse) => void;
  readonly onDispatchShipment?: (shipment: ShipmentResponse) => void;
  readonly onDeliverShipment?: (shipment: ShipmentResponse) => void;
  readonly onShiprocketShipment?: (shipment: ShipmentResponse) => void;
  readonly onManualFallback?: (shipment: ShipmentResponse) => void;
  readonly onShipmentException?: (shipment: ShipmentResponse) => void;
  readonly onShipmentRto?: (
    shipment: ShipmentResponse,
    target: "RTO" | "RETURNED_TO_ORIGIN",
  ) => void;
  readonly onRecordCodCollection?: (cod: MerchantCodCollectionView) => void;
  readonly onReconcileCodCollection?: (cod: MerchantCodCollectionView) => void;
}) {
  const currency = order.currency ?? "INR";
  const orderItemsById = new Map<string, MerchantOrderLineView>();
  for (const item of order.items ?? []) {
    if (item.itemId) orderItemsById.set(item.itemId, item);
  }
  const committedByOrderItem = computeCommittedQtyByOrderItem(shipments);
  const hasEligibleToShip = (order.items ?? []).some(
    (item) => computeEligibleToShipQty(item, committedByOrderItem) > 0,
  );
  const orderEligibleForShipments =
    (order.status === "CONFIRMED" || order.status === "PROCESSING") &&
    !order.exceptionFlag &&
    hasEligibleToShip;
  const history = order.statusHistory ?? [];
  const effectiveCod = codCollection ?? paymentSummary?.codCollection ?? null;

  return (
    <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
      {/* 1. Commercial order status history */}
      <SurfaceCard
        title="Order status timeline"
        description="Commercial lifecycle transitions recorded in backend order history."
      >
        {history.length === 0 ? (
          <p className="text-sm text-ink-muted">No status history events recorded.</p>
        ) : (
          <ol className="space-y-3 border-l-2 border-border pl-4 text-sm">
            {history.map((entry, idx) => (
              <li key={entry.id ?? `hist-${idx}`} className="space-y-1">
                <div className="flex flex-wrap items-center gap-2">
                  {entry.priorStatus ? (
                    <>
                      <OrderStatusBadge status={entry.priorStatus} />
                      <span className="text-xs text-ink-muted" aria-hidden="true">
                        →
                      </span>
                    </>
                  ) : null}
                  <OrderStatusBadge status={entry.newStatus} />
                  {entry.actorType ? (
                    <Badge tone="neutral">{entry.actorType.replaceAll("_", " ")}</Badge>
                  ) : null}
                </div>
                <p className="text-xs text-ink-muted">{formatOrderTimestamp(entry.occurredAt)}</p>
                {entry.reason ? <p className="text-xs text-ink">{entry.reason}</p> : null}
              </li>
            ))}
          </ol>
        )}
      </SurfaceCard>

      {/* 2. Payment lifecycle (ORDER_VIEW gated) */}
      <SurfaceCard
        title="Payment lifecycle"
        description="Independent gateway transactions and refund records (read-only view)."
      >
        {!canViewFinancials ? (
          <Alert tone="info" title="Payment details restricted">
            Requires ORDER_VIEW permission. Fulfilment roles cannot inspect payment transactions or
            refund records.
          </Alert>
        ) : paymentLoading ? (
          <div className="space-y-2">
            <Skeleton className="h-5 w-1/2" />
            <Skeleton className="h-12 w-full" />
          </div>
        ) : paymentError ? (
          <Alert tone="danger" title="Unable to load payment summary">
            {getMerchantErrorMessage(paymentError)}
          </Alert>
        ) : (
          <div className="space-y-3">
            {paymentSummary?.financialExceptionPresent ? (
              <Alert tone="danger" title="Financial exception present">
                This order has a payment or refund exception requiring review in payment
                reconciliation.
              </Alert>
            ) : null}
            {(paymentSummary?.transactions ?? []).length === 0 ? (
              <p className="text-sm text-ink-muted">
                No gateway payment transactions recorded for this order.
              </p>
            ) : (
              <ul className="space-y-2">
                {(paymentSummary?.transactions ?? []).map((tx) => (
                  <li
                    key={tx.transactionId ?? tx.providerPaymentId}
                    className="rounded-[6px] border border-border p-3 text-xs space-y-1"
                  >
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <div className="flex flex-wrap items-center gap-1.5">
                        <Badge tone="neutral">{tx.type ?? "TX"}</Badge>
                        <PaymentStatusBadge status={tx.commercialStatus} />
                      </div>
                      <span className="font-mono text-sm font-semibold tabular-nums text-ink">
                        {formatOrderMoney(tx.amountPaise, tx.currency ?? currency)}
                      </span>
                    </div>
                    <p className="text-ink-muted">{formatOrderTimestamp(tx.occurredAt)}</p>
                    {tx.providerPaymentId ? (
                      <p className="font-mono text-ink-muted">Ref: {tx.providerPaymentId}</p>
                    ) : null}
                    {tx.exceptionReason ? (
                      <p className="text-danger">{tx.exceptionReason}</p>
                    ) : null}
                  </li>
                ))}
              </ul>
            )}

            {(paymentSummary?.refunds ?? []).length > 0 ? (
              <div className="border-t border-border pt-3 space-y-2">
                <h3 className="text-xs font-semibold uppercase tracking-[0.04em] text-ink-muted">
                  Refund & exception records
                </h3>
                <ul className="space-y-2">
                  {(paymentSummary?.refunds ?? []).map((ref) => (
                    <li
                      key={ref.refundId}
                      className="rounded-[6px] border border-border p-3 text-xs space-y-1"
                    >
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <div className="flex flex-wrap items-center gap-1.5">
                          <Badge tone={ref.status === "SUCCEEDED" ? "success" : "warning"}>
                            {ref.status ?? "REFUND"}
                          </Badge>
                          {ref.executionStage ? (
                            <Badge tone="neutral">{ref.executionStage.replaceAll("_", " ")}</Badge>
                          ) : null}
                          {ref.exceptionRequired ? <Badge tone="danger">Exception</Badge> : null}
                          {ref.outcomeUncertainty && ref.outcomeUncertainty !== "NONE" ? (
                            <Badge tone="warning">
                              {ref.outcomeUncertainty.replaceAll("_", " ")}
                            </Badge>
                          ) : null}
                        </div>
                        <span className="font-mono font-semibold tabular-nums text-ink">
                          {formatOrderMoney(ref.amountPaise, ref.currency ?? currency)}
                        </span>
                      </div>
                      {ref.reason ? <p className="text-ink">{ref.reason}</p> : null}
                      {ref.providerRefundId || ref.providerRefundStatus ? (
                        <p className="font-mono text-ink-muted">
                          {ref.providerRefundId ? `Refund ref: ${ref.providerRefundId}` : ""}
                          {ref.providerRefundId && ref.providerRefundStatus ? " · " : ""}
                          {ref.providerRefundStatus ? `Provider: ${ref.providerRefundStatus}` : ""}
                        </p>
                      ) : null}
                      {typeof ref.attempts === "number" && typeof ref.maxAttempts === "number" ? (
                        <p className="text-ink-muted">
                          Reconciliation attempts: {ref.attempts}/{ref.maxAttempts}
                          {ref.lastReconciledAt
                            ? ` · Last checked ${formatOrderTimestamp(ref.lastReconciledAt)}`
                            : ""}
                        </p>
                      ) : null}
                      {ref.lastError ? <p className="text-danger">{ref.lastError}</p> : null}
                    </li>
                  ))}
                </ul>
              </div>
            ) : null}
            <p className="text-xs text-ink-muted">
              Pending captures and automatic gateway refunds are reconciled by the background
              worker. Initiate manual refunds from Refunds &amp; cumulative capacity below.
            </p>
          </div>
        )}
      </SurfaceCard>

      {/* 3. COD collection ledger (ORDER_VIEW gated; shown for COD or when COD record exists) */}
      {order.paymentMethod === "COD" || effectiveCod ? (
        <SurfaceCard
          title="COD collection ledger"
          description="Cash-on-delivery obligation tracked independently from delivery status. Collection requires ORDER_VIEW + step-up MFA; reconciliation requires FINANCE_EXPORT + step-up MFA."
        >
          {!canViewFinancials ? (
            <Alert tone="info" title="COD ledger restricted">
              Requires ORDER_VIEW permission. Fulfilment roles do not see cash reconciliation data.
            </Alert>
          ) : codLoading ? (
            <Skeleton className="h-14 w-full" />
          ) : codError ? (
            <Alert tone="danger" title="Unable to load COD collection">
              {getMerchantErrorMessage(codError)}
            </Alert>
          ) : !effectiveCod ? (
            <p className="text-sm text-ink-muted">No COD collection record found for this order.</p>
          ) : (
            <div className="space-y-3 text-sm">
              <div className="flex flex-wrap items-center gap-2">
                <CodStatusBadge status={effectiveCod.status} />
                {effectiveCod.collectionSource ? (
                  <Badge tone="neutral">{effectiveCod.collectionSource.replaceAll("_", " ")}</Badge>
                ) : null}
              </div>
              <dl className="space-y-1.5 text-xs">
                <div className="flex justify-between gap-2">
                  <dt className="text-ink-muted">Expected amount</dt>
                  <dd className="font-mono font-semibold tabular-nums text-ink">
                    {formatOrderMoney(
                      effectiveCod.expectedAmountPaise,
                      effectiveCod.currency ?? currency,
                    )}
                  </dd>
                </div>
                <div className="flex justify-between gap-2">
                  <dt className="text-ink-muted">Collected amount</dt>
                  <dd className="font-mono tabular-nums text-ink">
                    {formatOrderMoney(
                      effectiveCod.collectedAmountPaise ?? 0,
                      effectiveCod.currency ?? currency,
                    )}
                  </dd>
                </div>
                {effectiveCod.collectionEvidence ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Evidence</dt>
                    <dd className="text-right text-ink">{effectiveCod.collectionEvidence}</dd>
                  </div>
                ) : null}
                {effectiveCod.collectedAt ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Collected at</dt>
                    <dd className="text-ink">{formatOrderTimestamp(effectiveCod.collectedAt)}</dd>
                  </div>
                ) : null}
                {effectiveCod.collectedBySummary ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Collected by</dt>
                    <dd className="font-mono text-ink">{effectiveCod.collectedBySummary}</dd>
                  </div>
                ) : null}
                {effectiveCod.reconciledAt ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Reconciled at</dt>
                    <dd className="text-ink">{formatOrderTimestamp(effectiveCod.reconciledAt)}</dd>
                  </div>
                ) : null}
                {effectiveCod.reconciledBySummary ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Reconciled by</dt>
                    <dd className="font-mono text-ink">{effectiveCod.reconciledBySummary}</dd>
                  </div>
                ) : null}
                {effectiveCod.remittanceRef ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Remittance ref</dt>
                    <dd className="font-mono text-ink">{effectiveCod.remittanceRef}</dd>
                  </div>
                ) : null}
                {effectiveCod.failureReason ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Failure reason</dt>
                    <dd className="text-danger">{effectiveCod.failureReason}</dd>
                  </div>
                ) : null}
                {effectiveCod.returnReason ? (
                  <div className="flex justify-between gap-2">
                    <dt className="text-ink-muted">Return reason</dt>
                    <dd className="text-ink-muted">{effectiveCod.returnReason}</dd>
                  </div>
                ) : null}
              </dl>
              <div className="flex flex-wrap items-center gap-2 pt-1">
                {effectiveCod.status === "DUE" && onRecordCodCollection ? (
                  <PermissionGate anyOf={["ORDER_VIEW"]}>
                    <Button
                      type="button"
                      size="sm"
                      onClick={() => onRecordCodCollection(effectiveCod)}
                    >
                      Record cash collected
                    </Button>
                  </PermissionGate>
                ) : null}
                {effectiveCod.status === "COLLECTED" && onReconcileCodCollection ? (
                  <PermissionGate anyOf={["FINANCE_EXPORT"]}>
                    <Button
                      type="button"
                      size="sm"
                      onClick={() => onReconcileCodCollection(effectiveCod)}
                    >
                      Reconcile remittance
                    </Button>
                  </PermissionGate>
                ) : null}
              </div>
              {effectiveCod.status === "COLLECTED" && !canReconcileCod ? (
                <p className="text-xs text-ink-muted">
                  Remittance reconciliation requires FINANCE_EXPORT permission.
                </p>
              ) : null}
              <p className="text-xs text-ink-muted">
                Delivery confirmation does not mark COD collected or reconciled.
              </p>
            </div>
          )}
        </SurfaceCard>
      ) : null}

      {/* 4. Shipments & tracking (ORDER_FULFILMENT_VIEW gated) */}
      <SurfaceCard
        title="Shipments & tracking"
        description="Partial or full shipment records and lazy-loaded carrier tracking history."
        headerAction={
          canViewFulfilment && orderEligibleForShipments && onCreateShipment ? (
            <PermissionGate anyOf={["ORDER_FULFIL_SHIP"]}>
              <Button size="sm" onClick={onCreateShipment}>
                <PackagePlus className="h-4 w-4" aria-hidden="true" />
                Create shipment
              </Button>
            </PermissionGate>
          ) : undefined
        }
      >
        {!canViewFulfilment ? (
          <Alert tone="info" title="Shipment details restricted">
            Requires ORDER_FULFILMENT_VIEW permission.
          </Alert>
        ) : (
          <>
            <ShippingConnectionBanner
              canManageIntegrations={canManageIntegrations}
              connections={shippingConnections}
              isLoading={shippingConnectionsLoading}
              isError={shippingConnectionsError}
            />
            {shipmentsLoading ? (
              <div className="space-y-2">
                <Skeleton className="h-16 w-full" />
              </div>
            ) : shipmentsError ? (
              <Alert tone="danger" title="Unable to load shipments">
                {getMerchantErrorMessage(shipmentsError)}
              </Alert>
            ) : shipments.length === 0 ? (
              <p className="text-sm text-ink-muted">No shipments created for this order yet.</p>
            ) : (
              <ul className="space-y-3">
                {shipments.map((shipment) => (
                  <ShipmentCard
                    key={shipment.id}
                    tenantId={tenantId}
                    orderId={order.orderId ?? ""}
                    shipment={shipment}
                    orderItemsById={orderItemsById}
                    onPack={onPackShipment}
                    onDispatch={onDispatchShipment}
                    onDeliver={onDeliverShipment}
                    onShiprocket={onShiprocketShipment}
                    onManualFallback={onManualFallback}
                    onException={onShipmentException}
                    onRto={onShipmentRto}
                  />
                ))}
              </ul>
            )}
          </>
        )}
      </SurfaceCard>
    </div>
  );
}
