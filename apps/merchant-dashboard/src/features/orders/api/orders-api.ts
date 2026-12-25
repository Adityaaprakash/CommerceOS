import type { MerchantOrderPageResponse, MerchantOrderSummaryView } from "@commerceos/api-client";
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
