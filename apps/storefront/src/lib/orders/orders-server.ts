import crypto from "node:crypto";
import type {
  OrderCreditNoteListResponse,
  OrderInvoiceListResponse,
  ShopperOrderDetailResponse,
  ShopperOrderPageResponse,
  ShopperOrderPaymentSummaryResponse,
  ShopperShipmentResponse,
} from "@commerceos/api-client";
import type {
  AuthenticatedAccountContext,
  SsrAccountResourceResult,
} from "../account/account-server";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import { assertServerRuntime } from "../config/env.server";
import { signInternalTenantHost } from "../security/hmac";

assertServerRuntime("apps/storefront/src/lib/orders/orders-server");

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

async function signedOrdersGet<T>(
  ctx: AuthenticatedAccountContext,
  backendPath: string,
  query = "",
  fetchImpl?: typeof fetch,
): Promise<SsrAccountResourceResult<T>> {
  if (!ctx.env.internalHmacSecret) {
    return { status: "UNAVAILABLE" };
  }
  const hostWithPort = ctx.port ? `${ctx.host}:${ctx.port}` : ctx.host;
  const signed = signInternalTenantHost({
    base64Secret: ctx.env.internalHmacSecret,
    method: "GET",
    requestUriPath: backendPath,
    host: ctx.host,
  });
  const client = createServerBackendClient({
    backendOrigin: ctx.env.backendOrigin,
    timeoutMs: ctx.env.requestTimeoutMs,
    requestId: crypto.randomUUID(),
    fetchImpl,
  });
  try {
    const res = await client.requestJson<T>(`${backendPath}${query}`, {
      method: "GET",
      trustedInternalHeaders: {
        ...signed.headers,
        "X-Internal-Tenant-Host": hostWithPort,
      },
      trustedShopperCookie: ctx.approvedCookie,
      trustedForwardedProto: ctx.scheme,
    });
    return { status: "OK", data: res.data };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (error.status === 401) {
        return { status: "UNAUTHORIZED" };
      }
      if (error.status === 403 || error.status === 404) {
        return { status: "NOT_FOUND" };
      }
    }
    return { status: "UNAVAILABLE" };
  }
}

export function fetchSsrShopperOrders(
  ctx: AuthenticatedAccountContext,
  cursor?: string | null,
  limit = 10,
): Promise<SsrAccountResourceResult<ShopperOrderPageResponse>> {
  const qs = new URLSearchParams();
  if (cursor && cursor.trim().length > 0) {
    qs.set("cursor", cursor.trim());
  }
  qs.set("limit", String(limit));
  return signedOrdersGet<ShopperOrderPageResponse>(
    ctx,
    "/api/v1/account/orders",
    `?${qs.toString()}`,
  );
}

export function fetchSsrShopperOrderDetail(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<ShopperOrderDetailResponse>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedOrdersGet<ShopperOrderDetailResponse>(ctx, `/api/v1/account/orders/${orderId}`);
}

export function fetchSsrShopperOrderShipments(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<readonly ShopperShipmentResponse[]>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedOrdersGet<readonly ShopperShipmentResponse[]>(
    ctx,
    `/api/v1/account/orders/${orderId}/shipments`,
  );
}

export function fetchSsrShopperOrderPayments(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<ShopperOrderPaymentSummaryResponse>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedOrdersGet<ShopperOrderPaymentSummaryResponse>(
    ctx,
    `/api/v1/account/orders/${orderId}/payments`,
  );
}

export function fetchSsrShopperOrderInvoices(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<OrderInvoiceListResponse>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedOrdersGet<OrderInvoiceListResponse>(
    ctx,
    `/api/v1/account/orders/${orderId}/invoices`,
  );
}

export function fetchSsrShopperOrderCreditNotes(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<OrderCreditNoteListResponse>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedOrdersGet<OrderCreditNoteListResponse>(
    ctx,
    `/api/v1/account/orders/${orderId}/credit-notes`,
  );
}
