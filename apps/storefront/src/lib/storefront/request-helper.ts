import crypto from "node:crypto";
import { createServerBackendClient, type ServerBackendResponse } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { signInternalTenantHost } from "../security/hmac";
import { resolveIncomingStorefrontHost } from "../tenant/host-resolution";

assertServerRuntime("apps/storefront/src/lib/storefront/request-helper");

export interface StorefrontReadContext {
  readonly headers: Headers;
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
  readonly requestId?: string;
}

export type SignedStorefrontGetResult<T> =
  | { readonly ok: true; readonly response: ServerBackendResponse<T>; readonly host: string }
  | { readonly ok: false; readonly reason: "UNRESOLVED_HOST" | "MISSING_SECRET" };

export async function signedStorefrontGet<T>(
  context: StorefrontReadContext,
  uriPath: string,
  queryString = "",
): Promise<SignedStorefrontGetResult<T>> {
  assertServerRuntime("signedStorefrontGet");

  const env = context.env ?? loadServerStorefrontEnv();
  const hostResolution = resolveIncomingStorefrontHost({
    headers: context.headers,
    trustForwardedHost: env.trustForwardedHost,
    trustedProxyHosts: env.trustedProxyHosts,
    baseDomain: env.baseDomain,
  });

  if (!hostResolution.ok) {
    return { ok: false, reason: "UNRESOLVED_HOST" };
  }

  if (!env.internalHmacSecret) {
    return { ok: false, reason: "MISSING_SECRET" };
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: "GET",
    requestUriPath: uriPath,
    host: hostResolution.host,
    nowMs: context.nowMs,
  });

  const client = createServerBackendClient({
    backendOrigin: env.backendOrigin,
    timeoutMs: env.requestTimeoutMs,
    requestId: context.requestId ?? crypto.randomUUID(),
    fetchImpl: context.fetchImpl,
  });

  const targetPath = queryString ? `${uriPath}?${queryString}` : uriPath;
  const response = await client.requestJson<T>(targetPath, {
    method: "GET",
    trustedInternalHeaders: signed.headers,
  });

  return { ok: true, response, host: hostResolution.host };
}
