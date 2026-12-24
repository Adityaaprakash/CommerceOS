import type {
  AddonDefinitionResponse,
  AddonPageResponse,
  CreateAddonRequest,
  ProductAddonsResponse,
  ReplaceProductAddonsRequest,
  UpdateAddonRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type CatalogAddonType = NonNullable<AddonDefinitionResponse["type"]>;

export interface ListCatalogAddonsParams {
  readonly type?: CatalogAddonType;
  readonly active?: boolean;
  readonly cursor?: string;
  readonly limit?: number;
}

/**
 * Lists tenant-scoped generic add-on definitions (`TEXT`, `NUMBER`, `OPTION_COMPONENT`)
 * using HMAC-signed keyset pagination.
 */
export function listCatalogAddons(
  apiClient: MerchantApiClient,
  params: ListCatalogAddonsParams = {},
  signal?: AbortSignal,
): Promise<AddonPageResponse> {
  const search = new URLSearchParams();
  if (params.type) {
    search.set("type", params.type);
  }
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
  return apiClient.request<AddonPageResponse>(qs ? `/merchant/addons?${qs}` : "/merchant/addons", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function getCatalogAddon(
  apiClient: MerchantApiClient,
  addonId: string,
  signal?: AbortSignal,
): Promise<AddonDefinitionResponse> {
  return apiClient.request<AddonDefinitionResponse>(
    `/merchant/addons/${encodeURIComponent(addonId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createCatalogAddon(
  apiClient: MerchantApiClient,
  payload: CreateAddonRequest,
  signal?: AbortSignal,
): Promise<AddonDefinitionResponse> {
  return apiClient.request<AddonDefinitionResponse>("/merchant/addons", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateCatalogAddon(
  apiClient: MerchantApiClient,
  addonId: string,
  expectedVersion: number,
  payload: UpdateAddonRequest,
  signal?: AbortSignal,
): Promise<AddonDefinitionResponse> {
  return apiClient.request<AddonDefinitionResponse>(
    `/merchant/addons/${encodeURIComponent(addonId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function getProductAddons(
  apiClient: MerchantApiClient,
  productId: string,
  signal?: AbortSignal,
): Promise<ProductAddonsResponse> {
  return apiClient.request<ProductAddonsResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/addons`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function replaceProductAddons(
  apiClient: MerchantApiClient,
  productId: string,
  expectedVersion: number,
  payload: ReplaceProductAddonsRequest,
  signal?: AbortSignal,
): Promise<ProductAddonsResponse> {
  return apiClient.request<ProductAddonsResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/addons`,
    {
      method: "PUT",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}
