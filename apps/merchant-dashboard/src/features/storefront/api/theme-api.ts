import type {
  MerchantThemeMediaListResponse,
  MerchantThemeRevisionView,
  MerchantThemeStateResponse,
  SaveThemeDraftRequest,
  ThemeDraftValidationResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function getMerchantThemeState(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<MerchantThemeStateResponse> {
  return apiClient.request<MerchantThemeStateResponse>("/merchant/storefront/theme", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function saveMerchantThemeDraft(
  apiClient: MerchantApiClient,
  ifMatchVersion: number,
  payload: SaveThemeDraftRequest,
  signal?: AbortSignal,
): Promise<MerchantThemeRevisionView> {
  return apiClient.request<MerchantThemeRevisionView>("/merchant/storefront/theme/draft", {
    method: "PUT",
    includeTenantHeader: true,
    ifMatchVersion,
    body: payload,
    signal,
  });
}

export function validateMerchantThemeDraft(
  apiClient: MerchantApiClient,
  payload: SaveThemeDraftRequest,
  signal?: AbortSignal,
): Promise<ThemeDraftValidationResponse> {
  return apiClient.request<ThemeDraftValidationResponse>(
    "/merchant/storefront/theme/draft/validate",
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function listMerchantThemeMedia(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<MerchantThemeMediaListResponse> {
  return apiClient.request<MerchantThemeMediaListResponse>("/merchant/storefront/theme/media", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}
