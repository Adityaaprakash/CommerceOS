import type {
  CollectionPageResponse,
  CollectionResponse,
  CreateCollectionRequest,
  ReplaceCollectionProductsRequest,
  UpdateCollectionRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type CatalogCollectionStatus = NonNullable<CollectionResponse["status"]>;

export interface ListCatalogCollectionsParams {
  readonly status?: CatalogCollectionStatus;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listCatalogCollections(
  apiClient: MerchantApiClient,
  params: ListCatalogCollectionsParams = {},
  signal?: AbortSignal,
): Promise<CollectionPageResponse> {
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
  return apiClient.request<CollectionPageResponse>(
    qs ? `/merchant/collections?${qs}` : "/merchant/collections",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getCatalogCollection(
  apiClient: MerchantApiClient,
  collectionId: string,
  signal?: AbortSignal,
): Promise<CollectionResponse> {
  return apiClient.request<CollectionResponse>(
    `/merchant/collections/${encodeURIComponent(collectionId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createCatalogCollection(
  apiClient: MerchantApiClient,
  payload: CreateCollectionRequest,
  signal?: AbortSignal,
): Promise<CollectionResponse> {
  return apiClient.request<CollectionResponse>("/merchant/collections", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateCatalogCollection(
  apiClient: MerchantApiClient,
  collectionId: string,
  expectedVersion: number,
  payload: UpdateCollectionRequest,
  signal?: AbortSignal,
): Promise<CollectionResponse> {
  return apiClient.request<CollectionResponse>(
    `/merchant/collections/${encodeURIComponent(collectionId)}`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function replaceCollectionProducts(
  apiClient: MerchantApiClient,
  collectionId: string,
  expectedVersion: number,
  payload: ReplaceCollectionProductsRequest,
  signal?: AbortSignal,
): Promise<CollectionResponse> {
  return apiClient.request<CollectionResponse>(
    `/merchant/collections/${encodeURIComponent(collectionId)}/products`,
    {
      method: "PUT",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      body: payload,
      signal,
    },
  );
}

export function publishCatalogCollection(
  apiClient: MerchantApiClient,
  collectionId: string,
  expectedVersion: number,
  signal?: AbortSignal,
): Promise<CollectionResponse> {
  return apiClient.request<CollectionResponse>(
    `/merchant/collections/${encodeURIComponent(collectionId)}/publish`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      signal,
    },
  );
}

export function archiveCatalogCollection(
  apiClient: MerchantApiClient,
  collectionId: string,
  expectedVersion: number,
  signal?: AbortSignal,
): Promise<CollectionResponse> {
  return apiClient.request<CollectionResponse>(
    `/merchant/collections/${encodeURIComponent(collectionId)}/archive`,
    {
      method: "POST",
      includeTenantHeader: true,
      ifMatchVersion: expectedVersion,
      signal,
    },
  );
}
