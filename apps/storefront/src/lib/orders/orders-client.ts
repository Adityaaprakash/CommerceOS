import {
  createApiClientConfig,
  createCredentialedRequestInit,
  type CsrfTokenResponse,
  type OrderCreditNoteListResponse,
  type OrderInvoiceListResponse,
  type OrderInvoiceResponse,
  type ShopperOrderDetailResponse,
  type ShopperOrderPageResponse,
  type ShopperOrderPaymentSummaryResponse,
  type ShopperShipmentResponse,
  type TrackingChallengeRequest,
  type TrackingChallengeResponse,
  type TrackingVerifyRequest,
} from "@commerceos/api-client";
import { getPublicStorefrontEnv } from "../config/env.public";
import {
  createMalformedResponseError,
  isJsonMediaType,
  normalizeProblemDetails,
  normalizeTransportFailure,
} from "../api/errors";

export interface BrowserOrdersClientOptions {
  readonly basePath?: string;
  readonly timeoutMs?: number;
  readonly fetchImpl?: typeof fetch;
}

export interface BrowserOrdersClient {
  getCsrfToken(signal?: AbortSignal): Promise<CsrfTokenResponse>;
  listOrders(
    cursor?: string | null,
    limit?: number,
    signal?: AbortSignal,
  ): Promise<ShopperOrderPageResponse>;
  getOrderDetail(orderId: string, signal?: AbortSignal): Promise<ShopperOrderDetailResponse>;
  listOrderShipments(
    orderId: string,
    signal?: AbortSignal,
  ): Promise<readonly ShopperShipmentResponse[]>;
  getOrderPayments(
    orderId: string,
    signal?: AbortSignal,
  ): Promise<ShopperOrderPaymentSummaryResponse>;
  listOrderInvoices(orderId: string, signal?: AbortSignal): Promise<OrderInvoiceListResponse>;
  getOrderInvoice(
    orderId: string,
    shipmentId?: string,
    signal?: AbortSignal,
  ): Promise<OrderInvoiceResponse>;
  listOrderCreditNotes(orderId: string, signal?: AbortSignal): Promise<OrderCreditNoteListResponse>;
  requestTrackingChallenge(
    payload: TrackingChallengeRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<TrackingChallengeResponse>;
  verifyTrackingChallenge(
    payload: TrackingVerifyRequest,
    csrfToken: string,
    signal?: AbortSignal,
  ): Promise<ShopperOrderDetailResponse>;
  getTrackedGuestOrder(orderId: string, signal?: AbortSignal): Promise<ShopperOrderDetailResponse>;
  listTrackedGuestShipments(
    orderId: string,
    signal?: AbortSignal,
  ): Promise<readonly ShopperShipmentResponse[]>;
  getTrackedGuestPayments(
    orderId: string,
    signal?: AbortSignal,
  ): Promise<ShopperOrderPaymentSummaryResponse>;
}

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

function normalizeUuid(raw: string): string {
  const clean = raw.trim().toLowerCase();
  if (!UUID_RE.test(clean)) {
    throw new Error("Invalid order identifier.");
  }
  return clean;
}

function normalizeSameOriginPath(path: string): string {
  const trimmed = path.trim();
  if (
    !trimmed.startsWith("/") ||
    trimmed.startsWith("//") ||
    trimmed.includes("://") ||
    trimmed.includes("\\")
  ) {
    throw new Error("Browser orders client only permits safe same-origin relative paths.");
  }
  return trimmed;
}

export function createBrowserOrdersClient(
  options: BrowserOrdersClientOptions = {},
): BrowserOrdersClient {
  const publicEnv = getPublicStorefrontEnv();
  const safeBasePath = normalizeSameOriginPath(options.basePath ?? publicEnv.apiBasePath);
  const config = createApiClientConfig({ baseUrl: safeBasePath });
  const timeoutMs = Math.min(Math.max(options.timeoutMs ?? 10_000, 250), 30_000);
  const fetchFn = options.fetchImpl ?? fetch;

  async function executeRequest<T>(
    relativePath: string,
    init: RequestInit,
    externalSignal?: AbortSignal,
  ): Promise<T> {
    const url = `${config.baseUrl}${normalizeSameOriginPath(relativePath)}`;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    const onAbort = () => controller.abort();
    if (externalSignal) {
      if (externalSignal.aborted) {
        clearTimeout(timer);
        controller.abort();
      } else {
        externalSignal.addEventListener("abort", onAbort, { once: true });
      }
    }
    try {
      const response = await fetchFn(url, { ...init, signal: controller.signal });
      const contentType = response.headers.get("content-type");
      let payload: unknown = null;
      if (isJsonMediaType(contentType)) {
        const text = await response.text();
        if (text.length > 0) {
          try {
            payload = JSON.parse(text) as unknown;
          } catch {
            if (response.ok) throw createMalformedResponseError();
          }
        }
      } else if (response.ok) {
        throw createMalformedResponseError();
      }
      if (!response.ok) {
        throw normalizeProblemDetails(response.status, payload, response.headers);
      }
      return payload as T;
    } catch (error) {
      throw normalizeTransportFailure(error);
    } finally {
      clearTimeout(timer);
      externalSignal?.removeEventListener("abort", onAbort);
    }
  }

  return {
    getCsrfToken(signal) {
      return executeRequest<CsrfTokenResponse>(
        "/auth/csrf",
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listOrders(cursor, limit = 10, signal) {
      const qs = new URLSearchParams();
      if (cursor) qs.set("cursor", cursor);
      if (limit) qs.set("limit", String(limit));
      const suffix = qs.toString() ? `?${qs.toString()}` : "";
      return executeRequest<ShopperOrderPageResponse>(
        `/account/orders${suffix}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    getOrderDetail(orderId, signal) {
      return executeRequest<ShopperOrderDetailResponse>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId))}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listOrderShipments(orderId, signal) {
      return executeRequest<readonly ShopperShipmentResponse[]>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId))}/shipments`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    getOrderPayments(orderId, signal) {
      return executeRequest<ShopperOrderPaymentSummaryResponse>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId))}/payments`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listOrderInvoices(orderId, signal) {
      return executeRequest<OrderInvoiceListResponse>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId))}/invoices`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    getOrderInvoice(orderId, shipmentId, signal) {
      const suffix = shipmentId
        ? `?shipmentId=${encodeURIComponent(normalizeUuid(shipmentId))}`
        : "";
      return executeRequest<OrderInvoiceResponse>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId))}/invoice${suffix}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listOrderCreditNotes(orderId, signal) {
      return executeRequest<OrderCreditNoteListResponse>(
        `/account/orders/${encodeURIComponent(normalizeUuid(orderId))}/credit-notes`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    requestTrackingChallenge(payload, csrfToken, signal) {
      return executeRequest<TrackingChallengeResponse>(
        "/track/challenges",
        createCredentialedRequestInit({ method: "POST", csrfToken, body: payload }),
        signal,
      );
    },
    verifyTrackingChallenge(payload, csrfToken, signal) {
      return executeRequest<ShopperOrderDetailResponse>(
        "/track/verify",
        createCredentialedRequestInit({ method: "POST", csrfToken, body: payload }),
        signal,
      );
    },
    getTrackedGuestOrder(orderId, signal) {
      return executeRequest<ShopperOrderDetailResponse>(
        `/track/orders/${encodeURIComponent(normalizeUuid(orderId))}`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    listTrackedGuestShipments(orderId, signal) {
      return executeRequest<readonly ShopperShipmentResponse[]>(
        `/track/orders/${encodeURIComponent(normalizeUuid(orderId))}/shipments`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
    getTrackedGuestPayments(orderId, signal) {
      return executeRequest<ShopperOrderPaymentSummaryResponse>(
        `/track/orders/${encodeURIComponent(normalizeUuid(orderId))}/payments`,
        createCredentialedRequestInit({ method: "GET" }),
        signal,
      );
    },
  };
}
