import type {
  CreateMerchantExportRequest,
  MerchantExportDownloadResponse,
  MerchantExportJobResponse,
  MerchantExportPageResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export type ExportJobTypeValue = "SALES" | "INVENTORY" | "TAX";
export type ExportJobStatusValue =
  | "PENDING"
  | "PROCESSING"
  | "RETRY_PENDING"
  | "READY"
  | "FAILED"
  | "EXPIRED";

export interface ListExportsParams {
  readonly type?: ExportJobTypeValue;
  readonly status?: ExportJobStatusValue;
  readonly cursor?: string;
  readonly limit?: number;
}

export function listExportJobs(
  apiClient: MerchantApiClient,
  params: ListExportsParams,
  signal?: AbortSignal,
): Promise<MerchantExportPageResponse> {
  const search = new URLSearchParams();
  if (params.type) search.set("type", params.type);
  if (params.status) search.set("status", params.status);
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<MerchantExportPageResponse>(`/merchant/exports${qs ? `?${qs}` : ""}`, {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function getExportJob(
  apiClient: MerchantApiClient,
  exportId: string,
  signal?: AbortSignal,
): Promise<MerchantExportJobResponse> {
  return apiClient.request<MerchantExportJobResponse>(
    `/merchant/exports/${encodeURIComponent(exportId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createExportJob(
  apiClient: MerchantApiClient,
  payload: CreateMerchantExportRequest,
  idempotencyKey: string,
): Promise<MerchantExportJobResponse> {
  return apiClient.request<MerchantExportJobResponse>("/merchant/exports", {
    method: "POST",
    includeTenantHeader: true,
    idempotencyKey,
    body: payload,
  });
}

export function getExportDownload(
  apiClient: MerchantApiClient,
  exportId: string,
  signal?: AbortSignal,
): Promise<MerchantExportDownloadResponse> {
  return apiClient.request<MerchantExportDownloadResponse>(
    `/merchant/exports/${encodeURIComponent(exportId)}/download`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}
