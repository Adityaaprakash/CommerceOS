import type {
  CreateTaxRuleRequest,
  MerchantSettingsResponse,
  ProductTaxClass,
  TaxRulePageResponse,
  TaxRuleResponse,
  TaxRuleStatus,
  UpdateMerchantSettingsRequest,
  UpdateTaxRuleRequest,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export interface ListTaxRulesParams {
  readonly taxClass?: ProductTaxClass;
  readonly status?: TaxRuleStatus;
  readonly hsnCode?: string;
  readonly cursor?: string;
  readonly limit?: number;
}

export function getMerchantSettings(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<MerchantSettingsResponse> {
  return apiClient.request<MerchantSettingsResponse>("/merchant/settings", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function updateMerchantSettings(
  apiClient: MerchantApiClient,
  ifMatchVersion: number,
  payload: UpdateMerchantSettingsRequest,
  signal?: AbortSignal,
): Promise<MerchantSettingsResponse> {
  return apiClient.request<MerchantSettingsResponse>("/merchant/settings", {
    method: "PATCH",
    body: payload,
    ifMatchVersion,
    includeTenantHeader: true,
    signal,
  });
}

export function listTaxRules(
  apiClient: MerchantApiClient,
  params: ListTaxRulesParams = {},
  signal?: AbortSignal,
): Promise<TaxRulePageResponse> {
  const search = new URLSearchParams();
  if (params.taxClass) {
    search.set("taxClass", params.taxClass);
  }
  if (params.status) {
    search.set("status", params.status);
  }
  if (params.hsnCode && params.hsnCode.trim().length > 0) {
    search.set("hsnCode", params.hsnCode.trim());
  }
  if (params.cursor) {
    search.set("cursor", params.cursor);
  }
  if (params.limit !== undefined) {
    search.set("limit", String(params.limit));
  }
  const qs = search.toString();
  return apiClient.request<TaxRulePageResponse>(
    qs ? `/merchant/tax-rules?${qs}` : "/merchant/tax-rules",
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getTaxRule(
  apiClient: MerchantApiClient,
  taxRuleId: string,
  signal?: AbortSignal,
): Promise<TaxRuleResponse> {
  return apiClient.request<TaxRuleResponse>(
    `/merchant/tax-rules/${encodeURIComponent(taxRuleId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function createTaxRule(
  apiClient: MerchantApiClient,
  payload: CreateTaxRuleRequest,
  signal?: AbortSignal,
): Promise<TaxRuleResponse> {
  return apiClient.request<TaxRuleResponse>("/merchant/tax-rules", {
    method: "POST",
    body: payload,
    includeTenantHeader: true,
    signal,
  });
}

export function updateTaxRule(
  apiClient: MerchantApiClient,
  taxRuleId: string,
  ifMatchVersion: number,
  payload: UpdateTaxRuleRequest,
  signal?: AbortSignal,
): Promise<TaxRuleResponse> {
  return apiClient.request<TaxRuleResponse>(
    `/merchant/tax-rules/${encodeURIComponent(taxRuleId)}`,
    {
      method: "PATCH",
      body: payload,
      ifMatchVersion,
      includeTenantHeader: true,
      signal,
    },
  );
}
