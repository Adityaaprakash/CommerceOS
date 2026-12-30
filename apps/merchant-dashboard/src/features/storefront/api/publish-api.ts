import type {
  RollbackPageRequest,
  RollbackThemeRequest,
  StorefrontPageHistoryResponse,
  StorefrontPublishResultResponse,
  StorefrontThemeHistoryResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function listMerchantThemeRevisions(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<StorefrontThemeHistoryResponse> {
  return apiClient.request<StorefrontThemeHistoryResponse>("/merchant/storefront/theme/revisions", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function publishMerchantThemeDraft(
  apiClient: MerchantApiClient,
  ifMatchDraftVersion: number,
  signal?: AbortSignal,
): Promise<StorefrontPublishResultResponse> {
  return apiClient.request<StorefrontPublishResultResponse>("/merchant/storefront/theme/publish", {
    method: "POST",
    includeTenantHeader: true,
    ifMatchVersion: ifMatchDraftVersion,
    signal,
  });
}

export function rollbackMerchantTheme(
  apiClient: MerchantApiClient,
  ifMatchPublishedVersion: number,
  payload: RollbackThemeRequest,
  signal?: AbortSignal,
): Promise<StorefrontPublishResultResponse> {
  return apiClient.request<StorefrontPublishResultResponse>("/merchant/storefront/theme/rollback", {
    method: "POST",
    includeTenantHeader: true,
    ifMatchVersion: ifMatchPublishedVersion,
    body: payload,
    signal,
  });
}

export function listMerchantPageRevisions(
  apiClient: MerchantApiClient,
  slug: string,
  signal?: AbortSignal,
): Promise<StorefrontPageHistoryResponse> {
  return apiClient.request<StorefrontPageHistoryResponse>(
    `/merchant/storefront/pages/${encodeURIComponent(slug)}/revisions`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function publishMerchantPageDraft(
  apiClient: MerchantApiClient,
  slug: string,
  ifMatchDraftVersion: number,
  signal?: AbortSignal,
): Promise<StorefrontPublishResultResponse> {
  return apiClient.request<StorefrontPublishResultResponse>(
    `/merchant/storefront/pages/${encodeURIComponent(slug)}/publish`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: ifMatchDraftVersion,
      signal,
    },
  );
}

export function rollbackMerchantPage(
  apiClient: MerchantApiClient,
  slug: string,
  ifMatchPublishedVersion: number,
  payload: RollbackPageRequest,
  signal?: AbortSignal,
): Promise<StorefrontPublishResultResponse> {
  return apiClient.request<StorefrontPublishResultResponse>(
    `/merchant/storefront/pages/${encodeURIComponent(slug)}/rollback`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: ifMatchPublishedVersion,
      body: payload,
      signal,
    },
  );
}
