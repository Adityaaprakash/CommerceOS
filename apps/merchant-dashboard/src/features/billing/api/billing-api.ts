import type {
  BillingInvoiceDownloadResponse,
  BillingInvoiceView,
  InitiateSubscriptionChangeRequest,
  MerchantSubscriptionResponse,
  PlanCatalogItemView,
  SubscriptionOperationResponse,
  SubscriptionRecoveryResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function getMerchantSubscription(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<MerchantSubscriptionResponse> {
  return apiClient.request<MerchantSubscriptionResponse>("/merchant/subscription", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function listSubscriptionPlans(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<PlanCatalogItemView[]> {
  return apiClient.request<PlanCatalogItemView[]>("/merchant/subscription/plans", {
    method: "GET",
    includeTenantHeader: true,
    signal,
  });
}

export function initiatePlanChange(
  apiClient: MerchantApiClient,
  payload: InitiateSubscriptionChangeRequest,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<SubscriptionOperationResponse> {
  return apiClient.request<SubscriptionOperationResponse>("/merchant/subscription/change-plan", {
    method: "POST",
    body: payload,
    idempotencyKey,
    includeTenantHeader: true,
    signal,
  });
}

export function listBillingInvoices(
  apiClient: MerchantApiClient,
  limit = 20,
  signal?: AbortSignal,
): Promise<BillingInvoiceView[]> {
  const safeLimit = Number.isInteger(limit) && limit >= 1 && limit <= 100 ? limit : 20;
  return apiClient.request<BillingInvoiceView[]>(
    `/merchant/subscription/invoices?limit=${safeLimit}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getBillingInvoiceDownload(
  apiClient: MerchantApiClient,
  invoiceId: string,
  signal?: AbortSignal,
): Promise<BillingInvoiceDownloadResponse> {
  return apiClient.request<BillingInvoiceDownloadResponse>(
    `/merchant/subscription/invoices/${encodeURIComponent(invoiceId)}/download`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function recoverMerchantSubscription(
  apiClient: MerchantApiClient,
  signal?: AbortSignal,
): Promise<SubscriptionRecoveryResponse> {
  return apiClient.request<SubscriptionRecoveryResponse>("/merchant/subscription/recover", {
    method: "POST",
    includeTenantHeader: true,
    signal,
  });
}
