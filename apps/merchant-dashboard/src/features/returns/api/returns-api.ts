import type {
  CancellationResponse,
  CreateCancellationRequest,
  CreateExchangeRequest,
  ExchangeResponse,
  InitiateReturnEvidenceRequest,
  InspectReturnRequest,
  ReceiveReturnRequest,
  ReturnEvidenceDownloadResponse,
  ReturnEvidenceUploadResponse,
  ReturnResponse,
  ReviewCancellationRequest,
  ReviewReturnRequest,
  StockLocationListResponse,
  StockLocationResponse,
  UploadAuthorizationDto,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";
import {
  type PresignedUploadOptions,
  uploadFileToPresignedPost,
} from "../../catalog/api/media-api";

export async function listOrderCancellations(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<CancellationResponse[]> {
  const res = await apiClient.request<CancellationResponse[]>(
    `/merchant/orders/${encodeURIComponent(orderId)}/cancellation-requests`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
  return Array.isArray(res) ? res : [];
}

export function cancelMerchantOrder(
  apiClient: MerchantApiClient,
  orderId: string,
  payload: CreateCancellationRequest,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<CancellationResponse> {
  return apiClient.request<CancellationResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/cancel`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
      signal,
    },
  );
}

export function approveCancellation(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: ReviewCancellationRequest,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<CancellationResponse> {
  return apiClient.request<CancellationResponse>(
    `/merchant/cancellations/${encodeURIComponent(requestId)}/approve`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
      signal,
    },
  );
}

export function rejectCancellation(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: ReviewCancellationRequest,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<CancellationResponse> {
  return apiClient.request<CancellationResponse>(
    `/merchant/cancellations/${encodeURIComponent(requestId)}/reject`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
      signal,
    },
  );
}

export async function listReturns(
  apiClient: MerchantApiClient,
  params: { readonly orderId?: string } = {},
  signal?: AbortSignal,
): Promise<ReturnResponse[]> {
  const search = new URLSearchParams();
  if (params.orderId) search.set("orderId", params.orderId);
  const qs = search.toString();
  const res = await apiClient.request<ReturnResponse[]>(
    qs ? `/merchant/returns?${qs}` : "/merchant/returns",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
  return Array.isArray(res) ? res : [];
}

export function getReturnDetail(
  apiClient: MerchantApiClient,
  requestId: string,
  signal?: AbortSignal,
): Promise<ReturnResponse> {
  return apiClient.request<ReturnResponse>(`/merchant/returns/${encodeURIComponent(requestId)}`, {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function approveReturnRequest(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: ReviewReturnRequest,
  signal?: AbortSignal,
): Promise<ReturnResponse> {
  return apiClient.request<ReturnResponse>(
    `/merchant/returns/${encodeURIComponent(requestId)}/approve`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function rejectReturnRequest(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: ReviewReturnRequest,
  signal?: AbortSignal,
): Promise<ReturnResponse> {
  return apiClient.request<ReturnResponse>(
    `/merchant/returns/${encodeURIComponent(requestId)}/reject`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function initiateReturnEvidenceUpload(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: InitiateReturnEvidenceRequest,
  signal?: AbortSignal,
): Promise<ReturnEvidenceUploadResponse> {
  return apiClient.request<ReturnEvidenceUploadResponse>(
    `/merchant/returns/${encodeURIComponent(requestId)}/evidence/uploads`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function uploadReturnEvidenceToStorage(
  uploadSpec: ReturnEvidenceUploadResponse,
  file: File,
  options?: PresignedUploadOptions,
): Promise<void> {
  const auth: UploadAuthorizationDto = {
    url: uploadSpec.url,
    method: uploadSpec.method,
    formFields: uploadSpec.formFields,
    requiredHeaders: uploadSpec.requiredHeaders,
    maxBytes: uploadSpec.maxBytes,
  };
  return uploadFileToPresignedPost(auth, file, options);
}

export function completeReturnEvidenceUpload(
  apiClient: MerchantApiClient,
  evidenceId: string,
  signal?: AbortSignal,
): Promise<void> {
  return apiClient.request<void>(
    `/merchant/returns/evidence/${encodeURIComponent(evidenceId)}/complete`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: {},
      signal,
    },
  );
}

export function getReturnEvidenceDownloadUrl(
  apiClient: MerchantApiClient,
  evidenceId: string,
  signal?: AbortSignal,
): Promise<ReturnEvidenceDownloadResponse> {
  return apiClient.request<ReturnEvidenceDownloadResponse>(
    `/merchant/returns/evidence/${encodeURIComponent(evidenceId)}/download`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export async function listStockLocations(
  apiClient: MerchantApiClient,
  activeOnly = true,
  signal?: AbortSignal,
): Promise<StockLocationResponse[]> {
  const qs = activeOnly ? "?active=true" : "";
  const res = await apiClient.request<StockLocationListResponse>(`/merchant/stock-locations${qs}`, {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
  return Array.isArray(res?.items) ? res.items : [];
}

export function receiveReturnItem(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: ReceiveReturnRequest,
  signal?: AbortSignal,
): Promise<ReturnResponse> {
  return apiClient.request<ReturnResponse>(
    `/merchant/returns/${encodeURIComponent(requestId)}/receive`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function inspectReturnItem(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: InspectReturnRequest,
  signal?: AbortSignal,
): Promise<ReturnResponse> {
  return apiClient.request<ReturnResponse>(
    `/merchant/returns/${encodeURIComponent(requestId)}/inspect`,
    {
      method: "POST",
      includeTenantHeader: true,
      body: payload,
      signal,
    },
  );
}

export function createReplacementExchange(
  apiClient: MerchantApiClient,
  requestId: string,
  payload: CreateExchangeRequest,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<ExchangeResponse> {
  return apiClient.request<ExchangeResponse>(
    `/merchant/returns/${encodeURIComponent(requestId)}/exchange`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
      signal,
    },
  );
}

export async function listMerchantExchanges(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<ExchangeResponse[]> {
  const res = await apiClient.request<ExchangeResponse[]>("/merchant/exchanges", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
  return Array.isArray(res) ? res : [];
}

export function getMerchantExchange(
  apiClient: MerchantApiClient,
  exchangeId: string,
  signal?: AbortSignal,
): Promise<ExchangeResponse> {
  return apiClient.request<ExchangeResponse>(
    `/merchant/exchanges/${encodeURIComponent(exchangeId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}
