import { useMemo, useState } from "react";
import { useQuery, useQueryClient } from "@tanstack/react-query";
import { AlertTriangle, ArrowLeft, RefreshCw } from "lucide-react";
import { Link, useLocation, useParams } from "react-router";
import type {
  MerchantCodCollectionView,
  MerchantOrderLineView,
  ShipmentResponse,
} from "@commerceos/api-client";
import { Alert, Badge, Button, ErrorState, Skeleton } from "@commerceos/ui";
import { useMerchantRuntime } from "../../../app/providers/MerchantRuntimeContext";
import { PageHeader, SurfaceCard } from "../../../components/layout/PagePrimitives";
import { getMerchantErrorMessage, isMerchantApiError } from "../../../lib/api/errors";
import { merchantQueryKeys } from "../../../lib/query/query-keys";
import { createPermissionEvaluator } from "../../permissions/permissions";
import { useMerchantWorkspace } from "../../workspace/WorkspaceContext";
import {
  getOrderCodCollection,
  getOrderDetail,
  getOrderPaymentSummary,
  listOrderInvoices,
  listOrderShipments,
  listShippingConnections,
} from "../api/orders-api";
import { getOrderRefundSummary, listOrderCreditNotes } from "../api/refunds-api";
import { CodCollectionDialog, CodReconciliationDialog } from "../components/CodActionDialogs";
import { CreateShipmentDialog } from "../components/CreateShipmentDialog";
import { CreditNotesSection } from "../components/CreditNotesSection";
import { OrderCustomerAddressCard } from "../components/OrderCustomerAddressCard";
import { OrderFinancialBreakdown } from "../components/OrderFinancialBreakdown";
import { OrderInvoicesSection } from "../components/OrderInvoicesSection";
import { OrderItemsSection } from "../components/OrderItemsSection";
import { OrderLifecyclesSection } from "../components/OrderLifecyclesSection";
import { OrderRefundsSection } from "../components/OrderRefundsSection";
import { OrderStatusBadge, PaymentMethodBadge } from "../components/OrderStatusBadges";
import {
  listMerchantExchanges,
  listOrderCancellations,
  listReturns,
} from "../../returns/api/returns-api";
import { OrderCancellationsSection } from "../../returns/components/OrderCancellationsSection";
import { OrderReturnsSummarySection } from "../../returns/components/OrderReturnsSummarySection";
import {
  DeliverShipmentDialog,
  ManualDispatchDialog,
  PackShipmentDialog,
} from "../components/ShipmentActionDialogs";
import {
  ManualFallbackDialog,
  ShipmentExceptionDialog,
  ShipmentRtoDialog,
} from "../components/ShipmentLifecycleDialogs";
import { ShiprocketShipmentDialog } from "../components/ShiprocketShipmentDialog";
import { formatOrderTimestamp, sanitizeOrderReturnSearch } from "../order-format";

type ActiveFulfilmentDialog =
  | { readonly kind: "create" }
  | { readonly kind: "pack"; readonly shipment: ShipmentResponse }
  | { readonly kind: "dispatch"; readonly shipment: ShipmentResponse }
  | { readonly kind: "deliver"; readonly shipment: ShipmentResponse }
  | { readonly kind: "shiprocket"; readonly shipment: ShipmentResponse }
  | { readonly kind: "manual-fallback"; readonly shipment: ShipmentResponse }
  | { readonly kind: "exception"; readonly shipment: ShipmentResponse }
  | {
      readonly kind: "rto";
      readonly shipment: ShipmentResponse;
      readonly targetState: "RTO" | "RETURNED_TO_ORIGIN";
    }
  | { readonly kind: "cod-collect"; readonly cod: MerchantCodCollectionView }
  | { readonly kind: "cod-reconcile"; readonly cod: MerchantCodCollectionView }
  | null;

export function OrderDetailPage() {
  const { orderId = "" } = useParams<{ orderId: string }>();
  const location = useLocation();
  const queryClient = useQueryClient();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canViewFinancials = evaluator.hasPermission("ORDER_VIEW");
  const canReconcileCod = evaluator.hasPermission("FINANCE_EXPORT");
  const canViewFulfilment = evaluator.hasPermission("ORDER_FULFILMENT_VIEW");
  const canManageIntegrations = evaluator.hasPermission("INTEGRATIONS_MANAGE");

  const [activeDialog, setActiveDialog] = useState<ActiveFulfilmentDialog>(null);
  const [actionBanner, setActionBanner] = useState<{
    readonly title: string;
    readonly message: string;
  } | null>(null);

  const rawReturnState = (location.state as { orderReturnSearch?: unknown } | null)
    ?.orderReturnSearch;
  const backSearch = sanitizeOrderReturnSearch(rawReturnState);
  const backHref = `/orders${backSearch}`;

  const detailKey = merchantQueryKeys.tenant(tenantId).orderDetail(orderId);

  const orderQuery = useQuery({
    queryKey: [...detailKey, "detail"] as const,
    queryFn: ({ signal }) => getOrderDetail(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId),
    retry: false,
  });

  const paymentQuery = useQuery({
    queryKey: [...detailKey, "payments"] as const,
    queryFn: ({ signal }) => getOrderPaymentSummary(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId && canViewFinancials && orderQuery.isSuccess),
    retry: false,
  });

  const isCodOrder = orderQuery.data?.paymentMethod === "COD";

  const codQuery = useQuery({
    queryKey: [...detailKey, "cod"] as const,
    queryFn: ({ signal }) => getOrderCodCollection(apiClient, orderId, signal),
    enabled: Boolean(
      tenantId && orderId && canViewFinancials && orderQuery.isSuccess && isCodOrder,
    ),
    retry: false,
  });

  const shipmentsQuery = useQuery({
    queryKey: [...detailKey, "shipments"] as const,
    queryFn: ({ signal }) => listOrderShipments(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId && canViewFulfilment && orderQuery.isSuccess),
    retry: false,
  });

  const invoicesQuery = useQuery({
    queryKey: [...detailKey, "invoices"] as const,
    queryFn: ({ signal }) => listOrderInvoices(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId && canViewFinancials && orderQuery.isSuccess),
    retry: false,
  });

  const refundsQuery = useQuery({
    queryKey: tenantId
      ? merchantQueryKeys.tenant(tenantId).orderRefunds(orderId)
      : ["merchant", "orders", orderId, "refunds", "unselected"],
    queryFn: ({ signal }) => getOrderRefundSummary(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId && canViewFinancials && orderQuery.isSuccess),
    retry: false,
  });

  const creditNotesQuery = useQuery({
    queryKey: tenantId
      ? merchantQueryKeys.tenant(tenantId).orderCreditNotes(orderId)
      : ["merchant", "orders", orderId, "credit-notes", "unselected"],
    queryFn: ({ signal }) => listOrderCreditNotes(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId && canViewFinancials && orderQuery.isSuccess),
    retry: false,
  });

  const cancellationsQuery = useQuery({
    queryKey: tenantId
      ? merchantQueryKeys.tenant(tenantId).orderCancellations(orderId)
      : ["merchant", "orders", orderId, "cancellations", "unselected"],
    queryFn: ({ signal }) => listOrderCancellations(apiClient, orderId, signal),
    enabled: Boolean(tenantId && orderId && canViewFinancials && orderQuery.isSuccess),
    retry: false,
  });

  const returnsQuery = useQuery({
    queryKey: tenantId
      ? merchantQueryKeys.tenant(tenantId).orderReturns(orderId)
      : ["merchant", "orders", orderId, "returns", "unselected"],
    queryFn: ({ signal }) => listReturns(apiClient, { orderId }, signal),
    enabled: Boolean(
      tenantId && orderId && (canViewFinancials || canViewFulfilment) && orderQuery.isSuccess,
    ),
    retry: false,
  });

  const exchangesQuery = useQuery({
    queryKey: tenantId
      ? merchantQueryKeys.tenant(tenantId).exchanges()
      : ["merchant", "orders", "exchanges", "unselected"],
    queryFn: ({ signal }) => listMerchantExchanges(apiClient, signal),
    enabled: Boolean(tenantId && orderId && canViewFinancials && orderQuery.isSuccess),
    retry: false,
  });

  const shippingConnectionsQuery = useQuery({
    queryKey: [...merchantQueryKeys.tenant(tenantId).shipping(), "connections"] as const,
    queryFn: ({ signal }) => listShippingConnections(apiClient, signal),
    enabled: Boolean(
      tenantId && canManageIntegrations && canViewFulfilment && orderQuery.isSuccess,
    ),
    retry: false,
  });

  const orderItemsById = useMemo(() => {
    const map = new Map<string, MerchantOrderLineView>();
    for (const item of orderQuery.data?.items ?? []) {
      if (item.itemId) map.set(item.itemId, item);
    }
    return map;
  }, [orderQuery.data?.items]);

  async function refreshAfterMutation() {
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: detailKey }),
      queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).orders() }),
      queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).inventory() }),
      queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).returns() }),
      orderId
        ? queryClient.invalidateQueries({
            queryKey: merchantQueryKeys.tenant(tenantId).orderReturns(orderId),
          })
        : Promise.resolve(),
      orderId
        ? queryClient.invalidateQueries({
            queryKey: merchantQueryKeys.tenant(tenantId).orderRefunds(orderId),
          })
        : Promise.resolve(),
      orderId
        ? queryClient.invalidateQueries({
            queryKey: merchantQueryKeys.tenant(tenantId).orderCreditNotes(orderId),
          })
        : Promise.resolve(),
      queryClient.invalidateQueries({ queryKey: merchantQueryKeys.tenant(tenantId).exchanges() }),
    ]);
  }

  function refreshAll() {
    void orderQuery.refetch();
    if (canViewFinancials) {
      void paymentQuery.refetch();
      void invoicesQuery.refetch();
      void refundsQuery.refetch();
      void creditNotesQuery.refetch();
      void cancellationsQuery.refetch();
      void exchangesQuery.refetch();
      if (isCodOrder) void codQuery.refetch();
    }
    if (canViewFulfilment) {
      void shipmentsQuery.refetch();
    }
    if (canViewFinancials || canViewFulfilment) {
      void returnsQuery.refetch();
    }
  }

  const order = orderQuery.data;
  const orderExchanges = (exchangesQuery.data ?? []).filter((ex) => ex.originalOrderId === orderId);
  const replacementOriginExchange =
    (exchangesQuery.data ?? []).find((ex) => ex.replacementOrderId === orderId) ?? null;

  const isFetchingAny =
    orderQuery.isFetching ||
    paymentQuery.isFetching ||
    codQuery.isFetching ||
    shipmentsQuery.isFetching ||
    invoicesQuery.isFetching ||
    refundsQuery.isFetching ||
    creditNotesQuery.isFetching ||
    cancellationsQuery.isFetching ||
    returnsQuery.isFetching ||
    exchangesQuery.isFetching;

  if (orderQuery.isLoading) {
    return (
      <div className="space-y-6">
        <PageHeader
          title="Loading order…"
          breadcrumbs={[
            { label: "Overview", to: "/" },
            { label: "Orders", to: backHref },
            { label: "Order detail" },
          ]}
        />
        <SurfaceCard title="Order snapshot">
          <div className="space-y-3">
            <Skeleton className="h-6 w-1/3" />
            <Skeleton className="h-24 w-full" />
            <Skeleton className="h-24 w-full" />
          </div>
        </SurfaceCard>
      </div>
    );
  }

  if (orderQuery.isError || !order) {
    const notFound = isMerchantApiError(orderQuery.error) && orderQuery.error.status === 404;
    const forbidden = isMerchantApiError(orderQuery.error) && orderQuery.error.status === 403;
    return (
      <div className="space-y-6">
        <PageHeader
          title="Order detail"
          breadcrumbs={[
            { label: "Overview", to: "/" },
            { label: "Orders", to: backHref },
            { label: "Unavailable" },
          ]}
          actions={
            <Button asChild variant="outline">
              <Link to={backHref}>
                <ArrowLeft className="h-4 w-4" aria-hidden="true" />
                Back to orders
              </Link>
            </Button>
          }
        />
        <SurfaceCard title={notFound ? "Order not found" : "Unable to load order"}>
          <ErrorState
            title={
              notFound
                ? "Order not found in this workspace"
                : forbidden
                  ? "Access restricted"
                  : "Unable to load order"
            }
            description={
              notFound
                ? "The requested order does not exist or belongs to another merchant workspace."
                : getMerchantErrorMessage(orderQuery.error)
            }
            action={
              notFound || forbidden ? (
                <Button asChild variant="outline">
                  <Link to={backHref}>Back to orders</Link>
                </Button>
              ) : (
                <Button variant="outline" onClick={() => void orderQuery.refetch()}>
                  Retry
                </Button>
              )
            }
          />
        </SurfaceCard>
      </div>
    );
  }

  const isAnonymized =
    Boolean(order.anonymizedAt) ||
    Boolean(order.historicalCustomerExcluded) ||
    order.ownershipType === "ANONYMIZED";
  const shipments = shipmentsQuery.data?.items ?? [];

  return (
    <div className="space-y-6">
      <PageHeader
        title={order.orderNumber ?? "Order"}
        description={`Placed ${formatOrderTimestamp(order.createdAt)} · Workspace: ${activeWorkspace?.name ?? "Active workspace"}`}
        breadcrumbs={[
          { label: "Overview", to: "/" },
          { label: "Orders", to: backHref },
          { label: order.orderNumber ?? "Order detail" },
        ]}
        actions={
          <div className="flex flex-wrap items-center gap-2">
            <Button asChild variant="outline">
              <Link to={backHref}>
                <ArrowLeft className="h-4 w-4" aria-hidden="true" />
                Back to orders
              </Link>
            </Button>
            <Button variant="outline" onClick={refreshAll} loading={isFetchingAny}>
              <RefreshCw className="h-4 w-4" aria-hidden="true" />
              Refresh
            </Button>
          </div>
        }
      />

      {actionBanner ? (
        <Alert
          tone="success"
          title={actionBanner.title}
          action={
            <Button variant="ghost" size="sm" onClick={() => setActionBanner(null)}>
              Dismiss
            </Button>
          }
        >
          {actionBanner.message}
        </Alert>
      ) : null}

      <div className="flex flex-wrap items-center gap-2">
        <OrderStatusBadge status={order.status} />
        <PaymentMethodBadge method={order.paymentMethod} />
        {order.testOrder ? <Badge tone="warning">Test order</Badge> : null}
        {order.exceptionFlag ? (
          <Badge tone="danger">
            <AlertTriangle className="mr-1 h-3 w-3" aria-hidden="true" />
            Exception flagged
          </Badge>
        ) : null}
        {isAnonymized ? <Badge tone="neutral">Customer anonymized</Badge> : null}
        {order.reservationExpiresAt && order.status === "PENDING_PAYMENT" ? (
          <span className="text-xs text-ink-muted">
            Hold expires: {formatOrderTimestamp(order.reservationExpiresAt)}
          </span>
        ) : null}
      </div>

      {order.exceptionFlag ? (
        <Alert tone="danger" title="Order exception flagged">
          This order has an active exception flag. Review the payment lifecycle and resolve any
          exception before creating shipments.
        </Alert>
      ) : null}

      <OrderItemsSection items={order.items ?? []} currency={order.currency} />

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-2">
        <OrderFinancialBreakdown
          order={order}
          canViewFinancials={canViewFinancials}
          paymentSummary={paymentQuery.data}
        />
        <OrderCustomerAddressCard order={order} />
      </div>

      <OrderLifecyclesSection
        tenantId={tenantId}
        order={order}
        canViewFinancials={canViewFinancials}
        canReconcileCod={canReconcileCod}
        canViewFulfilment={canViewFulfilment}
        canManageIntegrations={canManageIntegrations}
        shippingConnections={shippingConnectionsQuery.data?.connections ?? []}
        shippingConnectionsLoading={shippingConnectionsQuery.isLoading}
        shippingConnectionsError={shippingConnectionsQuery.isError}
        paymentSummary={paymentQuery.data}
        paymentLoading={paymentQuery.isLoading}
        paymentError={paymentQuery.isError ? paymentQuery.error : null}
        codCollection={codQuery.data}
        codLoading={codQuery.isLoading}
        codError={codQuery.isError ? codQuery.error : null}
        shipments={shipments}
        shipmentsLoading={shipmentsQuery.isLoading}
        shipmentsError={shipmentsQuery.isError ? shipmentsQuery.error : null}
        onCreateShipment={() => setActiveDialog({ kind: "create" })}
        onPackShipment={(shipment) => setActiveDialog({ kind: "pack", shipment })}
        onDispatchShipment={(shipment) => setActiveDialog({ kind: "dispatch", shipment })}
        onDeliverShipment={(shipment) => setActiveDialog({ kind: "deliver", shipment })}
        onShiprocketShipment={(shipment) => setActiveDialog({ kind: "shiprocket", shipment })}
        onManualFallback={(shipment) => setActiveDialog({ kind: "manual-fallback", shipment })}
        onShipmentException={(shipment) => setActiveDialog({ kind: "exception", shipment })}
        onShipmentRto={(shipment, targetState) =>
          setActiveDialog({ kind: "rto", shipment, targetState })
        }
        onRecordCodCollection={(cod) => setActiveDialog({ kind: "cod-collect", cod })}
        onReconcileCodCollection={(cod) => setActiveDialog({ kind: "cod-reconcile", cod })}
      />

      <OrderInvoicesSection
        canViewFinancials={canViewFinancials}
        invoices={invoicesQuery.data?.items ?? []}
        isLoading={invoicesQuery.isLoading}
        isError={invoicesQuery.isError}
        error={invoicesQuery.error}
        onRetry={() => void invoicesQuery.refetch()}
      />

      <OrderRefundsSection
        order={order}
        canViewFinancials={canViewFinancials}
        refundSummary={refundsQuery.data}
        codCollection={codQuery.data ?? undefined}
        returns={returnsQuery.data ?? []}
        cancellations={cancellationsQuery.data ?? []}
        exchanges={orderExchanges}
        isLoading={refundsQuery.isLoading}
        isError={refundsQuery.isError}
        error={refundsQuery.error}
        onRetry={() => void refundsQuery.refetch()}
        onRefresh={refreshAfterMutation}
        onActionSuccess={(title, message) => setActionBanner({ title, message })}
      />

      <CreditNotesSection
        canViewFinancials={canViewFinancials}
        creditNoteList={creditNotesQuery.data}
        isLoading={creditNotesQuery.isLoading}
        isError={creditNotesQuery.isError}
        error={creditNotesQuery.error}
        onRetry={() => void creditNotesQuery.refetch()}
      />

      <OrderCancellationsSection
        tenantId={tenantId}
        order={order}
        canViewFinancials={canViewFinancials}
        cancellations={cancellationsQuery.data ?? []}
        isLoading={cancellationsQuery.isLoading}
        isError={cancellationsQuery.isError}
        error={cancellationsQuery.error}
        onRetry={() => void cancellationsQuery.refetch()}
      />

      <OrderReturnsSummarySection
        returns={returnsQuery.data ?? []}
        exchanges={orderExchanges}
        replacementOriginExchange={replacementOriginExchange}
        isLoading={returnsQuery.isLoading}
        isError={returnsQuery.isError}
        error={returnsQuery.error}
        onRetry={() => void returnsQuery.refetch()}
      />

      {activeDialog?.kind === "create" ? (
        <CreateShipmentDialog
          order={order}
          existingShipments={shipments}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "pack" ? (
        <PackShipmentDialog
          shipment={activeDialog.shipment}
          orderItemsById={orderItemsById}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "dispatch" ? (
        <ManualDispatchDialog
          shipment={activeDialog.shipment}
          orderItemsById={orderItemsById}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "deliver" ? (
        <DeliverShipmentDialog
          shipment={activeDialog.shipment}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "shiprocket" ? (
        <ShiprocketShipmentDialog
          shipment={activeDialog.shipment}
          isTestOrder={Boolean(order.testOrder)}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "manual-fallback" ? (
        <ManualFallbackDialog
          shipment={activeDialog.shipment}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "exception" ? (
        <ShipmentExceptionDialog
          shipment={activeDialog.shipment}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "rto" ? (
        <ShipmentRtoDialog
          shipment={activeDialog.shipment}
          targetState={activeDialog.targetState}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "Fulfilment updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "cod-collect" && order.orderId ? (
        <CodCollectionDialog
          orderId={order.orderId}
          orderNumber={order.orderNumber}
          cod={activeDialog.cod}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "COD ledger updated", message })}
        />
      ) : null}

      {activeDialog?.kind === "cod-reconcile" && order.orderId ? (
        <CodReconciliationDialog
          orderId={order.orderId}
          orderNumber={order.orderNumber}
          cod={activeDialog.cod}
          onClose={() => setActiveDialog(null)}
          onRefresh={refreshAfterMutation}
          onSuccess={(message) => setActionBanner({ title: "COD ledger updated", message })}
        />
      ) : null}
    </div>
  );
}
