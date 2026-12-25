import type {
  MerchantCustomerDetailResponse,
  MerchantCustomerPageResponse,
  PrivacyRequestPageResponse,
  PrivacyRequestResponse,
  ProcessPrivacyRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type PrivacyRequestStatusValue = NonNullable<PrivacyRequestResponse["status"]>;
export type PrivacyRequestTypeValue = NonNullable<PrivacyRequestResponse["type"]>;

export interface ListCustomersParams {
  readonly q?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export interface ListPrivacyRequestsParams {
  readonly status?: PrivacyRequestStatusValue;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listCustomers(
  apiClient: MerchantApiClient,
  params: ListCustomersParams = {},
  signal?: AbortSignal,
): Promise<MerchantCustomerPageResponse> {
  const search = new URLSearchParams();
  if (params.q && params.q.trim().length > 0) search.set("q", params.q.trim());
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<MerchantCustomerPageResponse>(
    qs ? `/merchant/customers?${qs}` : "/merchant/customers",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getCustomerDetail(
  apiClient: MerchantApiClient,
  customerId: string,
  signal?: AbortSignal,
): Promise<MerchantCustomerDetailResponse> {
  return apiClient.request<MerchantCustomerDetailResponse>(
    `/merchant/customers/${encodeURIComponent(customerId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listPrivacyRequests(
  apiClient: MerchantApiClient,
  params: ListPrivacyRequestsParams = {},
  signal?: AbortSignal,
): Promise<PrivacyRequestPageResponse> {
  const search = new URLSearchParams();
  if (params.status) search.set("status", params.status);
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<PrivacyRequestPageResponse>(
    qs ? `/merchant/privacy-requests?${qs}` : "/merchant/privacy-requests",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function processPrivacyRequest(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: ProcessPrivacyRequest,
  signal?: AbortSignal,
): Promise<PrivacyRequestResponse> {
  return apiClient.request<PrivacyRequestResponse>(
    `/merchant/privacy-requests/${encodeURIComponent(requestId)}/process`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}
