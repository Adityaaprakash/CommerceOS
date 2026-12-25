import type {
  CreateStockAdjustmentRequest,
  InventoryAdjustmentResponse,
  InventoryItemResponse,
  InventoryPageResponse,
  StockMovementPageResponse,
  UpdateInventoryThresholdRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export interface ListInventoryParams {
  readonly locationId?: string;
  readonly variantId?: string;
  readonly lowStock?: boolean;
  readonly cursor?: string;
  readonly limit?: number;
}

/**
 * Reads the authoritative balance projection. The inventory contract deliberately uses keyset
 * pagination and does not expose free-text or lifecycle filters.
 */
export function listInventory(
  apiClient: MerchantApiClient,
  params: ListInventoryParams = {},
  signal?: AbortSignal,
): Promise<InventoryPageResponse> {
  const search = new URLSearchParams();
  if (params.locationId) search.set("locationId", params.locationId);
  if (params.variantId) search.set("variantId", params.variantId);
  if (params.lowStock !== undefined) search.set("lowStock", String(params.lowStock));
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const query = search.toString();
  return apiClient.request<InventoryPageResponse>(
    query ? `/merchant/inventory?${query}` : "/merchant/inventory",
    { method: "GET", includeTenantHeader: true, signal },
  );
}

export function getInventoryItem(
  apiClient: MerchantApiClient,
  inventoryId: string,
  signal?: AbortSignal,
): Promise<InventoryItemResponse> {
  return apiClient.request<InventoryItemResponse>(
    `/merchant/inventory/${encodeURIComponent(inventoryId)}`,
    { method: "GET", includeTenantHeader: true, signal },
  );
}

export function listInventoryMovements(
  apiClient: MerchantApiClient,
  inventoryId: string,
  params: { readonly cursor?: string; readonly limit?: number } = {},
  signal?: AbortSignal,
): Promise<StockMovementPageResponse> {
  const search = new URLSearchParams();
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const query = search.toString();
  const path = `/merchant/inventory/${encodeURIComponent(inventoryId)}/movements`;
  return apiClient.request<StockMovementPageResponse>(query ? `${path}?${query}` : path, {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function adjustInventory(
  apiClient: MerchantApiClient,
  payload: CreateStockAdjustmentRequest,
  signal?: AbortSignal,
): Promise<InventoryAdjustmentResponse> {
  return apiClient.request<InventoryAdjustmentResponse>("/merchant/inventory/adjustments", {
    method: "POST",
    includeTenantHeader: true,
    body: payload,
    signal,
  });
}

export function updateInventoryThreshold(
  apiClient: MerchantApiClient,
  inventoryId: string,
  ifMatchVersion: number | string,
  payload: UpdateInventoryThresholdRequest,
  signal?: AbortSignal,
): Promise<InventoryItemResponse> {
  return apiClient.request<InventoryItemResponse>(
    `/merchant/inventory/${encodeURIComponent(inventoryId)}/threshold`,
    {
      method: "PATCH",
      includeTenantHeader: true,
      ifMatchVersion,
      body: payload,
      signal,
    },
  );
}
