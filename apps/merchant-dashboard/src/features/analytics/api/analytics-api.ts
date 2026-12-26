import type { MerchantAnalyticsResponse } from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type AnalyticsTimezoneValue = "UTC" | "Asia/Kolkata";

export type AnalyticsMetricFocusValue =
  | "ALL"
  | "NET_SALES"
  | "GROSS_SALES"
  | "GMV"
  | "ORDERS"
  | "UNITS"
  | "REFUNDS"
  | "COD_COLLECTED"
  | "CAPTURED_PAYMENT";

export interface MerchantAnalyticsQueryParams {
  readonly startDate: string;
  readonly endDate: string;
  readonly timezone: AnalyticsTimezoneValue;
  readonly currency?: "INR";
  readonly metric?: AnalyticsMetricFocusValue;
}

export async function getMerchantAnalytics(
  apiClient: MerchantApiClient,
  params: MerchantAnalyticsQueryParams,
  signal?: AbortSignal,
): Promise<MerchantAnalyticsResponse> {
  const search = new URLSearchParams({
    startDate: params.startDate,
    endDate: params.endDate,
    timezone: params.timezone,
    currency: params.currency ?? "INR",
    ...(params.metric ? { metric: params.metric } : {}),
  });
  return apiClient.request<MerchantAnalyticsResponse>(`/merchant/analytics?${search.toString()}`, {
    method: "GET",
    signal,
  });
}
