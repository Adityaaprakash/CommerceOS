import crypto from "node:crypto";
import type { PrivacyRequestPageResponse } from "@commerceos/api-client";
import type {
  AuthenticatedAccountContext,
  SsrAccountResourceResult,
} from "../account/account-server";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import { assertServerRuntime } from "../config/env.server";
import { signInternalTenantHost } from "../security/hmac";

assertServerRuntime("apps/storefront/src/lib/privacy/privacy-server");

export async function fetchSsrPrivacyRequests(
  ctx: AuthenticatedAccountContext,
  limit = 20,
  fetchImpl?: typeof fetch,
): Promise<SsrAccountResourceResult<PrivacyRequestPageResponse>> {
  if (!ctx.env.internalHmacSecret) {
    return { status: "UNAVAILABLE" };
  }
  const backendPath = "/api/v1/account/privacy-requests";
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
    const res = await client.requestJson<PrivacyRequestPageResponse>(
      `${backendPath}?limit=${limit}`,
      {
        method: "GET",
        trustedInternalHeaders: {
          ...signed.headers,
          "X-Internal-Tenant-Host": hostWithPort,
        },
        trustedShopperCookie: ctx.approvedCookie,
        trustedForwardedProto: ctx.scheme,
      },
    );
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
