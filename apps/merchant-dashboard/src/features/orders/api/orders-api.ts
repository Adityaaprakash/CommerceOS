import type {
  MerchantCodCollectionView,
  MerchantOrderDetailResponse,
  MerchantOrderPageResponse,
  MerchantOrderSummaryView,
  OrderPaymentSummaryResponse,
  OrderShipmentsResponse,
  ShipmentTrackingHistoryResponse,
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
