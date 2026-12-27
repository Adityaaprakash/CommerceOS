import type {
  ConfigurePaymentConnectionRequest,
  PaymentConnectionListResponse,
  PaymentConnectionTestResponse,
  PaymentConnectionView,
  PaymentMode,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function listPaymentConnections(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<PaymentConnectionListResponse> {
  return apiClient.request<PaymentConnectionListResponse>("/merchant/integrations/payments", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function getPaymentConnection(
  apiClient: MerchantApiClient,
  connectionId: string,
  signal?: AbortSignal,
): Promise<PaymentConnectionView> {
  return apiClient.request<PaymentConnectionView>(
    `/merchant/integrations/payments/${encodeURIComponent(connectionId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function configureOrRotatePaymentConnection(
  apiClient: MerchantApiClient,
  payload: ConfigurePaymentConnectionRequest,
  ifMatchVersion?: number,
  signal?: AbortSignal,
): Promise<PaymentConnectionView> {
  return apiClient.request<PaymentConnectionView>("/merchant/integrations/payments", {
    method: "PUT",
    body: payload,
    ...(ifMatchVersion !== undefined ? { ifMatchVersion } : {}),
    includeTenantHeader: true,
    signal,
  });
}

export function testPaymentConnection(
  apiClient: MerchantApiClient,
  mode: PaymentMode,
  signal?: AbortSignal,
): Promise<PaymentConnectionTestResponse> {
  const qs = new URLSearchParams({ mode }).toString();
  return apiClient.request<PaymentConnectionTestResponse>(
    `/merchant/integrations/payments/test?${qs}`,
    {
      method: "POST",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function disablePaymentConnection(
  apiClient: MerchantApiClient,
  connectionId: string,
  ifMatchVersion: number,
  signal?: AbortSignal,
): Promise<PaymentConnectionView> {
  return apiClient.request<PaymentConnectionView>(
    `/merchant/integrations/payments/${encodeURIComponent(connectionId)}/disable`,
    {
      method: "POST",
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}
