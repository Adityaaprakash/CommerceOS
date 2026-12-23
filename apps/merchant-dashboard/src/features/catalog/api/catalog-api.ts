import type { ProductPageResponse, ProductResponse, ProductStatus } from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export interface ListCatalogProductsParams {
  readonly status?: ProductStatus;
  readonly cursor?: string;
  readonly limit?: number;
}

/**
 * Lists products in the active merchant workspace using keyset pagination.
 * Backend supports `status`, `cursor`, and `limit` (1..100, default 20) ordered newest first.
 */
export function listCatalogProducts(
  apiClient: MerchantApiClient,
  params: ListCatalogProductsParams = {},
  signal?: AbortSignal,
): Promise<ProductPageResponse> {
  const search = new URLSearchParams();
  if (params.status) {
    search.set("status", params.status);
  }
  if (params.cursor) {
    search.set("cursor", params.cursor);
  }
  if (params.limit !== undefined) {
    search.set("limit", String(params.limit));
  }
  const qs = search.toString();
  return apiClient.request<ProductPageResponse>(
    qs ? `/merchant/products?${qs}` : "/merchant/products",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getCatalogProduct(
  apiClient: MerchantApiClient,
  productId: string,
  signal?: AbortSignal,
): Promise<ProductResponse> {
  return apiClient.request<ProductResponse>(`/merchant/products/${encodeURIComponent(productId)}`, {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function archiveCatalogProduct(
  apiClient: MerchantApiClient,
  productId: string,
  expectedVersion: number,
  signal?: AbortSignal,
): Promise<ProductResponse> {
  return apiClient.request<ProductResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/archive`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      signal,
    },
  );
}
