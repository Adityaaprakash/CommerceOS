import type {
  InitiateOrderRefundRequest,
  MerchantRefundDetailResponse,
  OrderCreditNoteListResponse,
  OrderInvoiceResponse,
  OrderRefundSummaryResponse,
  RefundCreditNoteReconciliationResponse,
} from "@commerceos/api-client";
import type { MerchantApiClient } from "../../../lib/api/merchant-client";

export function getOrderRefundSummary(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<OrderRefundSummaryResponse> {
  return apiClient.request<OrderRefundSummaryResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/refunds`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getRefundDetail(
  apiClient: MerchantApiClient,
  refundId: string,
  signal?: AbortSignal,
): Promise<MerchantRefundDetailResponse> {
  return apiClient.request<MerchantRefundDetailResponse>(
    `/merchant/refunds/${encodeURIComponent(refundId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function initiateOrderRefund(
  apiClient: MerchantApiClient,
  orderId: string,
  payload: InitiateOrderRefundRequest,
  idempotencyKey: string,
  signal?: AbortSignal,
): Promise<MerchantRefundDetailResponse> {
  return apiClient.request<MerchantRefundDetailResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/refunds`,
    {
      method: "POST",
      includeTenantHeader: true,
      idempotencyKey,
      body: payload,
      signal,
    },
  );
}

export function executePendingGatewayRefund(
  apiClient: MerchantApiClient,
  refundId: string,
  signal?: AbortSignal,
): Promise<MerchantRefundDetailResponse> {
  return apiClient.request<MerchantRefundDetailResponse>(
    `/merchant/refunds/${encodeURIComponent(refundId)}/execute`,
    {
      method: "POST",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function reconcileRefundCreditNotes(
  apiClient: MerchantApiClient,
  refundId: string,
  signal?: AbortSignal,
): Promise<RefundCreditNoteReconciliationResponse> {
  return apiClient.request<RefundCreditNoteReconciliationResponse>(
    `/merchant/refunds/${encodeURIComponent(refundId)}/credit-notes`,
    {
      method: "POST",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function listOrderCreditNotes(
  apiClient: MerchantApiClient,
  orderId: string,
  signal?: AbortSignal,
): Promise<OrderCreditNoteListResponse> {
  return apiClient.request<OrderCreditNoteListResponse>(
    `/merchant/orders/${encodeURIComponent(orderId)}/credit-notes`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}

export function getCreditNoteById(
  apiClient: MerchantApiClient,
  creditNoteId: string,
  signal?: AbortSignal,
): Promise<OrderInvoiceResponse> {
  return apiClient.request<OrderInvoiceResponse>(
    `/merchant/credit-notes/${encodeURIComponent(creditNoteId)}`,
    {
      method: "GET",
      includeTenantHeader: true,
      signal,
    },
  );
}
