import { useQuery } from "@tanstack/react-query";
import { AlertTriangle, ArrowLeft, RefreshCw } from "lucide-react";
import { Link, useLocation, useParams } from "react-router";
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
  listOrderShipments,
} from "../api/orders-api";
import { OrderCustomerAddressCard } from "../components/OrderCustomerAddressCard";
import { OrderFinancialBreakdown } from "../components/OrderFinancialBreakdown";
import { OrderItemsSection } from "../components/OrderItemsSection";
import { OrderLifecyclesSection } from "../components/OrderLifecyclesSection";
import { OrderStatusBadge, PaymentMethodBadge } from "../components/OrderStatusBadges";
import { formatOrderTimestamp, sanitizeOrderReturnSearch } from "../order-format";

export function OrderDetailPage() {
  const { orderId = "" } = useParams<{ orderId: string }>();
  const location = useLocation();
  const { apiClient } = useMerchantRuntime();
  const { activeTenantId, activeWorkspace, status: workspaceStatus } = useMerchantWorkspace();
  const tenantId = activeTenantId ?? "";

  const evaluator = createPermissionEvaluator(activeWorkspace, workspaceStatus === "ready");
  const canViewFinancials = evaluator.hasPermission("ORDER_VIEW");
  const canViewFulfilment = evaluator.hasPermission("ORDER_FULFILMENT_VIEW");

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

  function refreshAll() {
    void orderQuery.refetch();
    if (canViewFinancials) {
      void paymentQuery.refetch();
      if (isCodOrder) void codQuery.refetch();
    }
    if (canViewFulfilment) {
      void shipmentsQuery.refetch();
    }
  }

  const order = orderQuery.data;
  const isFetchingAny =
    orderQuery.isFetching ||
    paymentQuery.isFetching ||
    codQuery.isFetching ||
    shipmentsQuery.isFetching;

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
        canViewFulfilment={canViewFulfilment}
        paymentSummary={paymentQuery.data}
        paymentLoading={paymentQuery.isLoading}
        paymentError={paymentQuery.isError ? paymentQuery.error : null}
        codCollection={codQuery.data}
        codLoading={codQuery.isLoading}
        codError={codQuery.isError ? codQuery.error : null}
        shipments={shipmentsQuery.data?.items ?? []}
        shipmentsLoading={shipmentsQuery.isLoading}
        shipmentsError={shipmentsQuery.isError ? shipmentsQuery.error : null}
      />
    </div>
  );
}
