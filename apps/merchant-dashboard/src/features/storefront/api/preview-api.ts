import type { IssuedPreviewTokenResponse, IssuePreviewTokenRequest } from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function issueStorefrontPreviewToken(
  apiClient: MerchantApiClient,
  payload: IssuePreviewTokenRequest,
  signal?: AbortSignal,
): Promise<IssuedPreviewTokenResponse> {
  return apiClient.request<IssuedPreviewTokenResponse>("/merchant/storefront/preview-tokens", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}
