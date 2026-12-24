import type {
  CreateSizeGuideRequest,
  SizeGuidePageResponse,
  SizeGuideResponse,
  UpdateSizeGuideRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export interface ListSizeGuidesParams {
  readonly active?: boolean;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listSizeGuides(
  apiClient: MerchantApiClient,
  params: ListSizeGuidesParams = {},
  signal?: AbortSignal,
): Promise<SizeGuidePageResponse> {
  const search = new URLSearchParams();
  if (params.active !== undefined) {
    search.set("active", String(params.active));
  }
  if (params.cursor) {
    search.set("cursor", params.cursor);
  }
  if (params.limit !== undefined) {
    search.set("limit", String(params.limit));
  }
  const qs = search.toString();
  return apiClient.request<SizeGuidePageResponse>(
    qs ? `/merchant/size-guides?${qs}` : "/merchant/size-guides",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getSizeGuide(
  apiClient: MerchantApiClient,
  sizeGuideId: string,
  signal?: AbortSignal,
): Promise<SizeGuideResponse> {
  return apiClient.request<SizeGuideResponse>(
    `/merchant/size-guides/${encodeURIComponent(sizeGuideId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createSizeGuide(
  apiClient: MerchantApiClient,
  payload: CreateSizeGuideRequest,
  signal?: AbortSignal,
): Promise<SizeGuideResponse> {
  return apiClient.request<SizeGuideResponse>("/merchant/size-guides", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateSizeGuide(
  apiClient: MerchantApiClient,
  sizeGuideId: string,
  expectedVersion: number,
  payload: UpdateSizeGuideRequest,
  signal?: AbortSignal,
): Promise<SizeGuideResponse> {
  return apiClient.request<SizeGuideResponse>(
    `/merchant/size-guides/${encodeURIComponent(sizeGuideId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}
