import type {
  ConfigureShippingConnectionRequest,
  CreateShippingZoneRequest,
  ShippingConnectionListResponse,
  ShippingConnectionTestResponse,
  ShippingConnectionView,
  ShippingMode,
  ShippingZonePageResponse,
  ShippingZoneResponse,
  UpdateShippingZoneRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export interface ListShippingZonesParams {
  readonly cursor?: string;
  readonly limit?: number;
}

export function listShippingZones(
  apiClient: MerchantApiClient,
  params: ListShippingZonesParams = {},
  signal?: AbortSignal,
): Promise<ShippingZonePageResponse> {
  const search = new URLSearchParams();
  if (params.cursor) {
    search.set("cursor", params.cursor);
  }
  if (params.limit !== undefined) {
    search.set("limit", String(params.limit));
  }
  const qs = search.toString();
  return apiClient.request<ShippingZonePageResponse>(
    qs ? `/merchant/shipping-zones?${qs}` : "/merchant/shipping-zones",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getShippingZone(
  apiClient: MerchantApiClient,
  zoneId: string,
  signal?: AbortSignal,
): Promise<ShippingZoneResponse> {
  return apiClient.request<ShippingZoneResponse>(
    `/merchant/shipping-zones/${encodeURIComponent(zoneId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createShippingZone(
  apiClient: MerchantApiClient,
  payload: CreateShippingZoneRequest,
  signal?: AbortSignal,
): Promise<ShippingZoneResponse> {
  return apiClient.request<ShippingZoneResponse>("/merchant/shipping-zones", {
    method: "POST",
    body: payload,
    includeTenantHeader: true,
    signal,
  });
}

export function updateShippingZone(
  apiClient: MerchantApiClient,
  zoneId: string,
  ifMatchVersion: number,
  payload: UpdateShippingZoneRequest,
  signal?: AbortSignal,
): Promise<ShippingZoneResponse> {
  return apiClient.request<ShippingZoneResponse>(
    `/merchant/shipping-zones/${encodeURIComponent(zoneId)}`,
    {
      method: "PATCH",
      body: payload,
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listShippingConnections(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<ShippingConnectionListResponse> {
  return apiClient.request<ShippingConnectionListResponse>("/merchant/integrations/shipping", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function getShippingConnection(
  apiClient: MerchantApiClient,
  connectionId: string,
  signal?: AbortSignal,
): Promise<ShippingConnectionView> {
  return apiClient.request<ShippingConnectionView>(
    `/merchant/integrations/shipping/${encodeURIComponent(connectionId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function configureOrRotateShippingConnection(
  apiClient: MerchantApiClient,
  payload: ConfigureShippingConnectionRequest,
  ifMatchVersion?: number,
  signal?: AbortSignal,
): Promise<ShippingConnectionView> {
  return apiClient.request<ShippingConnectionView>("/merchant/integrations/shipping", {
    method: "PUT",
    body: payload,
    ...(ifMatchVersion !== undefined ? { ifMatchVersion } : {}),
    includeTenantHeader: true,
    signal,
  });
}

export function testShippingConnection(
  apiClient: MerchantApiClient,
  mode: ShippingMode,
  signal?: AbortSignal,
): Promise<ShippingConnectionTestResponse> {
  const qs = new URLSearchParams({ mode }).toString();
  return apiClient.request<ShippingConnectionTestResponse>(
    `/merchant/integrations/shipping/test?${qs}`,
    {
      method: "POST",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function disableShippingConnection(
  apiClient: MerchantApiClient,
  connectionId: string,
  ifMatchVersion: number,
  signal?: AbortSignal,
): Promise<ShippingConnectionView> {
  return apiClient.request<ShippingConnectionView>(
    `/merchant/integrations/shipping/${encodeURIComponent(connectionId)}/disable`,
    {
      method: "POST",
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}
