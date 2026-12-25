import type {
  AssignShiprocketAwbRequest,
  CreateShipmentRequest,
  CreateShiprocketShipmentRequest,
  DispatchShipmentRequest,
  ManualFallbackRequest,
  MerchantCodCollectionPageResponse,
  MerchantCodCollectionView,
  MerchantOrderDetailResponse,
  MerchantOrderPageResponse,
  MerchantOrderSummaryView,
  MerchantRefundListResponse,
  OrderInvoiceListResponse,
  OrderInvoiceResponse,
  OrderPaymentSummaryResponse,
  OrderShipmentsResponse,
  ReconcileCodCollectionRequest,
  RecordCodCollectionRequest,
  RecordShipmentExceptionRequest,
  RecordShipmentRtoRequest,
  ShipmentResponse,
  ShipmentTrackingHistoryResponse,
  ShippingConnectionListResponse,
  ShiprocketServiceabilityResponse,
} from "@commerceos/api-client";
import { isMerchantApiError } from "../../../lib/api/errors";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type OrderStatusValue = NonNullable<MerchantOrderSummaryView["status"]>;
export type OrderPaymentMethodValue = NonNullable<MerchantOrderSummaryView["paymentMethod"]>;

export interface ListOrdersParams {
  readonly status?: OrderStatusValue;
  readonly paymentMethod?: OrderPaymentMethodValue;
  readonly q?: string;
  readonly from?: string;
  readonly to?: string;
  readonly customerId?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listOrders(
  apiClient: MerchantApiClient,
  params: ListOrdersParams = {},
  signal?: AbortSignal,
): Promise<MerchantOrderPageResponse> {
  const search = new URLSearchParams();
  if (params.status) search.set("status", params.status);
  if (params.paymentMethod) search.set("paymentMethod", params.paymentMethod);
  if (params.q && params.q.trim().length > 0) search.set("q", params.q.trim());
  if (params.from) search.set("from", params.from);
  if (params.to) search.set("to", params.to);
  if (params.customerId) search.set("customerId", params.customerId);
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<MerchantOrderPageResponse>(
    qs ? `/merchant/orders?${qs}` : "/merchant/orders",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getOrderDetail(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<MerchantOrderDetailResponse> {
  return apiClient.request<MerchantOrderDetailResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getOrderPaymentSummary(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<OrderPaymentSummaryResponse> {
  return apiClient.request<OrderPaymentSummaryResponse>(
    `/merchant/payments/orders/${encodeURIComponent(orderId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export async function getOrderCodCollection(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<MerchantCodCollectionView | null> {
  try {
    return await apiClient.request<MerchantCodCollectionView>(
      `/merchant/orders/${encodeURIComponent(orderId)}/cod-collection`,
      {
        method: "GET",
        includeTenantHeader: true,
        signal,
      },
    );
  } catch (error) {
    if (isMerchantApiError(error) && error.status === 404) {
      return null;
    }
    throw error;
  }
}

export function listOrderShipments(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<OrderShipmentsResponse> {
  return apiClient.request<OrderShipmentsResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/shipments`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listShipmentTracking(
  apiClient: MerchantApiClient,
  shipmentId: string,
  signal?: AbortSignal,
): Promise<ShipmentTrackingHistoryResponse> {
  return apiClient.request<ShipmentTrackingHistoryResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/tracking`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createShipment(
  apiClient: MerchantApiClient,
  orderId: string,
  payload: CreateShipmentRequest,
  idempotencyKey: string,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/shipments`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
    },
  );
}

export function packShipment(
  apiClient: MerchantApiClient,
  shipmentId: string,
  idempotencyKey: string,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/pack`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
    },
  );
}

export function dispatchShipment(
  apiClient: MerchantApiClient,
  shipmentId: string,
  payload: DispatchShipmentRequest | undefined,
  idempotencyKey: string,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/dispatch`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      ...(payload && (payload.carrier || payload.trackingNumber || payload.trackingUrl)
        ? { body: payload }
        : {}),
    },
  );
}

export function deliverShipment(
  apiClient: MerchantApiClient,
  shipmentId: string,
  idempotencyKey: string,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/deliver`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
    },
  );
}

export function listOrderInvoices(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<OrderInvoiceListResponse> {
  return apiClient.request<OrderInvoiceListResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/invoices`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getInvoiceById(
  apiClient: MerchantApiClient,
  invoiceId: string,
  signal?: AbortSignal,
): Promise<OrderInvoiceResponse> {
  return apiClient.request<OrderInvoiceResponse>(
    `/merchant/invoices/${encodeURIComponent(invoiceId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listShippingConnections(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<ShippingConnectionListResponse> {
  return apiClient.request<ShippingConnectionListResponse>("/merchant/integrations/shipping", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function checkShiprocketServiceability(
  apiClient: MerchantApiClient,
  shipmentId: string,
  mode?: "TEST" | "LIVE",
  signal?: AbortSignal,
): Promise<ShiprocketServiceabilityResponse> {
  const qs = mode ? `?mode=${encodeURIComponent(mode)}` : "";
  return apiClient.request<ShiprocketServiceabilityResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/shiprocket/serviceability${qs}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createShiprocketShipment(
  apiClient: MerchantApiClient,
  shipmentId: string,
  payload: CreateShiprocketShipmentRequest,
  idempotencyKey: string,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/shiprocket/create`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
    },
  );
}

export function assignShiprocketAwb(
  apiClient: MerchantApiClient,
  shipmentId: string,
  payload: AssignShiprocketAwbRequest | undefined,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/shiprocket/assign-awb`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload ?? {},
    },
  );
}

export function scheduleShiprocketPickup(
  apiClient: MerchantApiClient,
  shipmentId: string,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/shiprocket/schedule-pickup`,
    {
      method: "POST",
      includeTenantHeader: true,
    },
  );
}

export function recordShipmentException(
  apiClient: MerchantApiClient,
  shipmentId: string,
  payload: RecordShipmentExceptionRequest,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/exception`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
    },
  );
}

export function recordShipmentRto(
  apiClient: MerchantApiClient,
  shipmentId: string,
  payload: RecordShipmentRtoRequest,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/rto`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
    },
  );
}

export function switchShipmentToManualFallback(
  apiClient: MerchantApiClient,
  shipmentId: string,
  payload: ManualFallbackRequest,
): Promise<ShipmentResponse> {
  return apiClient.request<ShipmentResponse>(
    `/merchant/shipments/${encodeURIComponent(shipmentId)}/manual-fallback`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
    },
  );
}

export type CodCollectionStatusValue = NonNullable<MerchantCodCollectionView["status"]>;

export interface ListCodCollectionsParams {
  readonly status?: CodCollectionStatusValue;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listCodCollections(
  apiClient: MerchantApiClient,
  params: ListCodCollectionsParams = {},
  signal?: AbortSignal,
): Promise<MerchantCodCollectionPageResponse> {
  const search = new URLSearchParams();
  if (params.status) search.set("status", params.status);
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<MerchantCodCollectionPageResponse>(
    qs ? `/merchant/cod-collections?${qs}` : "/merchant/cod-collections",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function recordCodCollection(
  apiClient: MerchantApiClient,
  orderId: string,
  payload: RecordCodCollectionRequest,
  idempotencyKey: string,
): Promise<MerchantCodCollectionView> {
  return apiClient.request<MerchantCodCollectionView>(
    `/merchant/orders/${encodeURIComponent(orderId)}/cod-collect`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
    },
  );
}

export function reconcileCodCollection(
  apiClient: MerchantApiClient,
  orderId: string,
  payload: ReconcileCodCollectionRequest,
  idempotencyKey: string,
): Promise<MerchantCodCollectionView> {
  return apiClient.request<MerchantCodCollectionView>(
    `/merchant/orders/${encodeURIComponent(orderId)}/cod-reconcile`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
    },
  );
}

export function listRefundsAndExceptions(
  apiClient: MerchantApiClient,
  limit = 50,
  signal?: AbortSignal,
): Promise<MerchantRefundListResponse> {
  return apiClient.request<MerchantRefundListResponse>(
    `/merchant/refunds?limit=${encodeURIComponent(String(limit))}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}
