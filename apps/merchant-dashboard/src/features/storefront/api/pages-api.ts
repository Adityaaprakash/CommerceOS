import type {
  CreateDraftPageRequest,
  MerchantPageDetailResponse,
  MerchantPageListResponse,
  MerchantPageRevisionView,
  SavePageDraftRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function listMerchantStorefrontPages(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<MerchantPageListResponse> {
  return apiClient.request<MerchantPageListResponse>("/merchant/storefront/pages", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function getMerchantStorefrontPage(
  apiClient: MerchantApiClient,
  slug: string,
  signal?: AbortSignal,
): Promise<MerchantPageDetailResponse> {
  return apiClient.request<MerchantPageDetailResponse>(
    `/merchant/storefront/pages/${encodeURIComponent(slug)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createMerchantDraftPage(
  apiClient: MerchantApiClient,
  payload: CreateDraftPageRequest,
  signal?: AbortSignal,
): Promise<MerchantPageRevisionView> {
  return apiClient.request<MerchantPageRevisionView>("/merchant/storefront/pages", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function saveMerchantPageDraft(
  apiClient: MerchantApiClient,
  slug: string,
  ifMatchVersion: number,
  payload: SavePageDraftRequest,
  signal?: AbortSignal,
): Promise<MerchantPageRevisionView> {
  return apiClient.request<MerchantPageRevisionView>(
    `/merchant/storefront/pages/${encodeURIComponent(slug)}/draft`,
    {
      method: "PUT",
      includeTenantHeader: true,
      ifMatchVersion,
      body: payload,
      signal,
    },
  );
}
