import type { MerchantAuditPageResponse } from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export interface ListAuditLogsParams {
  readonly from?: string;
  readonly to?: string;
  readonly action?: string;
  readonly actorId?: string;
  readonly resource?: string;
  readonly result?: "SUCCESS" | "FAILURE" | "DENIED";
  readonly cursor?: string;
  readonly limit?: number;
}

export function listMerchantAuditLogs(
  apiClient: MerchantApiClient,
  params: ListAuditLogsParams = {},
  signal?: AbortSignal,
): Promise<MerchantAuditPageResponse> {
  const search = new URLSearchParams();
  if (params.from) search.set("from", params.from);
  if (params.to) search.set("to", params.to);
  if (params.action?.trim()) search.set("action", params.action.trim().toUpperCase());
  if (params.actorId?.trim()) search.set("actorId", params.actorId.trim());
  if (params.resource?.trim()) search.set("resource", params.resource.trim());
  if (params.result) search.set("result", params.result);
  if (params.cursor) search.set("cursor", params.cursor);
  if (params.limit !== undefined) search.set("limit", String(params.limit));
  const qs = search.toString();
  return apiClient.request<MerchantAuditPageResponse>(
    qs ? `/merchant/audit-logs?${qs}` : "/merchant/audit-logs",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}
