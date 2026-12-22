import crypto from "node:crypto";
import type {
  CancellationResponse,
  ExchangeResponse,
  ReturnResponse,
} from "@commerceos/api-client";
import type {
  AuthenticatedAccountContext,
  SsrAccountResourceResult,
} from "../account/account-server";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import { assertServerRuntime } from "../config/env.server";
import { signInternalTenantHost } from "../security/hmac";

assertServerRuntime("apps/storefront/src/lib/after-sales/after-sales-server");

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

async function signedAfterSalesGet<T>(
  ctx: AuthenticatedAccountContext,
  backendPath: string,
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
    const res = await client.requestJson<T>(backendPath, {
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

export function fetchSsrOrderCancellations(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<readonly CancellationResponse[]>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedAfterSalesGet<readonly CancellationResponse[]>(
    ctx,
    `/api/v1/account/orders/${orderId}/cancellation-requests`,
  );
}

export function fetchSsrOrderReturns(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<readonly ReturnResponse[]>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedAfterSalesGet<readonly ReturnResponse[]>(
    ctx,
    `/api/v1/account/returns/orders/${orderId}`,
  );
}

export function fetchSsrOrderExchanges(
  ctx: AuthenticatedAccountContext,
  rawOrderId: string,
): Promise<SsrAccountResourceResult<readonly ExchangeResponse[]>> {
  const orderId = rawOrderId.trim().toLowerCase();
  if (!UUID_RE.test(orderId)) {
    return Promise.resolve({ status: "NOT_FOUND" });
  }
  return signedAfterSalesGet<readonly ExchangeResponse[]>(
    ctx,
    `/api/v1/account/returns/orders/${orderId}/exchanges`,
  );
}
