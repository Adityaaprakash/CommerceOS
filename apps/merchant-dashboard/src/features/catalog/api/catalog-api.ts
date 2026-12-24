import type {
  AttributePageResponse,
  AttributeResponse,
  AttributeValueResponse,
  CategoryPageResponse,
  CategoryResponse,
  CreateAttributeRequest,
  CreateAttributeValueRequest,
  CreateCategoryRequest,
  CreateProductRequest,
  CreateVariantRequest,
  ProductAttributesResponse,
  ProductCategoriesResponse,
  ProductPageResponse,
  ProductResponse,
  ProductStatus,
  ReplaceProductAttributesRequest,
  ReplaceProductCategoriesRequest,
  UpdateAttributeRequest,
  UpdateAttributeValueRequest,
  UpdateCategoryRequest,
  UpdateProductRequest,
  UpdateVariantRequest,
  VariantListResponse,
  VariantResponse,
} from "@commerceos/api-client";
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

export function createCatalogProduct(
  apiClient: MerchantApiClient,
  payload: CreateProductRequest,
  signal?: AbortSignal,
): Promise<ProductResponse> {
  return apiClient.request<ProductResponse>("/merchant/products", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateCatalogProduct(
  apiClient: MerchantApiClient,
  productId: string,
  expectedVersion: number,
  payload: UpdateProductRequest,
  signal?: AbortSignal,
): Promise<ProductResponse> {
  return apiClient.request<ProductResponse>(`/merchant/products/${encodeURIComponent(productId)}`, {
    method: "PATCH",
    includeTenantHeader: true,
    ifMatchVersion: expectedVersion,
    body: payload,
    signal,
  });
}

export function publishCatalogProduct(
  apiClient: MerchantApiClient,
  productId: string,
  expectedVersion: number,
  signal?: AbortSignal,
): Promise<ProductResponse> {
  return apiClient.request<ProductResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/publish`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      signal,
    },
  );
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

export function listProductVariants(
  apiClient: MerchantApiClient,
  productId: string,
  signal?: AbortSignal,
): Promise<VariantListResponse> {
  return apiClient.request<VariantListResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/variants`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createProductVariant(
  apiClient: MerchantApiClient,
  productId: string,
  payload: CreateVariantRequest,
  signal?: AbortSignal,
): Promise<VariantResponse> {
  return apiClient.request<VariantResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/variants`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function updateProductVariant(
  apiClient: MerchantApiClient,
  productId: string,
  variantId: string,
  expectedVersion: number,
  payload: UpdateVariantRequest,
  signal?: AbortSignal,
): Promise<VariantResponse> {
  return apiClient.request<VariantResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/variants/${encodeURIComponent(variantId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function listCatalogCategories(
  apiClient: MerchantApiClient,
  params: {
    readonly parentId?: string;
    readonly rootOnly?: boolean;
    readonly active?: boolean;
    readonly cursor?: string;
    readonly limit?: number;
  } = {},
  signal?: AbortSignal,
): Promise<CategoryPageResponse> {
  const search = new URLSearchParams();
  if (params.parentId) search.set("parentId", params.parentId);
  if (params.rootOnly !== undefined) search.set("rootOnly", String(params.rootOnly));
  if (params.active !== undefined) search.set("active", String(params.active));
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<CategoryPageResponse>(
    qs ? `/merchant/categories?${qs}` : "/merchant/categories",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createCatalogCategory(
  apiClient: MerchantApiClient,
  payload: CreateCategoryRequest,
  signal?: AbortSignal,
): Promise<CategoryResponse> {
  return apiClient.request<CategoryResponse>("/merchant/categories", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateCatalogCategory(
  apiClient: MerchantApiClient,
  categoryId: string,
  expectedVersion: number,
  payload: UpdateCategoryRequest,
  signal?: AbortSignal,
): Promise<CategoryResponse> {
  return apiClient.request<CategoryResponse>(
    `/merchant/categories/${encodeURIComponent(categoryId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function getProductCategories(
  apiClient: MerchantApiClient,
  productId: string,
  signal?: AbortSignal,
): Promise<ProductCategoriesResponse> {
  return apiClient.request<ProductCategoriesResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/categories`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function replaceProductCategories(
  apiClient: MerchantApiClient,
  productId: string,
  expectedVersion: number,
  payload: ReplaceProductCategoriesRequest,
  signal?: AbortSignal,
): Promise<ProductCategoriesResponse> {
  return apiClient.request<ProductCategoriesResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/categories`,
    {
      method: "PUT",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function listCatalogAttributes(
  apiClient: MerchantApiClient,
  params: {
    readonly variantAxis?: boolean;
    readonly filterable?: boolean;
    readonly cursor?: string;
    readonly limit?: number;
  } = {},
  signal?: AbortSignal,
): Promise<AttributePageResponse> {
  const search = new URLSearchParams();
  if (params.variantAxis !== undefined) search.set("variantAxis", String(params.variantAxis));
  if (params.filterable !== undefined) search.set("filterable", String(params.filterable));
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<AttributePageResponse>(
    qs ? `/merchant/attributes?${qs}` : "/merchant/attributes",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createCatalogAttribute(
  apiClient: MerchantApiClient,
  payload: CreateAttributeRequest,
  signal?: AbortSignal,
): Promise<AttributeResponse> {
  return apiClient.request<AttributeResponse>("/merchant/attributes", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateCatalogAttribute(
  apiClient: MerchantApiClient,
  attributeId: string,
  expectedVersion: number,
  payload: UpdateAttributeRequest,
  signal?: AbortSignal,
): Promise<AttributeResponse> {
  return apiClient.request<AttributeResponse>(
    `/merchant/attributes/${encodeURIComponent(attributeId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function addCatalogAttributeValue(
  apiClient: MerchantApiClient,
  attributeId: string,
  payload: CreateAttributeValueRequest,
  signal?: AbortSignal,
): Promise<AttributeValueResponse> {
  return apiClient.request<AttributeValueResponse>(
    `/merchant/attributes/${encodeURIComponent(attributeId)}/values`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function updateCatalogAttributeValue(
  apiClient: MerchantApiClient,
  attributeId: string,
  valueId: string,
  expectedVersion: number,
  payload: UpdateAttributeValueRequest,
  signal?: AbortSignal,
): Promise<AttributeValueResponse> {
  return apiClient.request<AttributeValueResponse>(
    `/merchant/attributes/${encodeURIComponent(attributeId)}/values/${encodeURIComponent(valueId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function getProductAttributes(
  apiClient: MerchantApiClient,
  productId: string,
  signal?: AbortSignal,
): Promise<ProductAttributesResponse> {
  return apiClient.request<ProductAttributesResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/attributes`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function replaceProductAttributes(
  apiClient: MerchantApiClient,
  productId: string,
  expectedVersion: number,
  payload: ReplaceProductAttributesRequest,
  signal?: AbortSignal,
): Promise<ProductAttributesResponse> {
  return apiClient.request<ProductAttributesResponse>(
    `/merchant/products/${encodeURIComponent(productId)}/attributes`,
    {
      method: "PUT",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}
