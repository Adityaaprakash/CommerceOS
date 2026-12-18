import crypto from "node:crypto";
import type { SessionResponse } from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { buildApprovedShopperCookieHeader, hasShopperSessionCookie } from "../security/cookies";
import { signInternalTenantHost } from "../security/hmac";
import { resolveIncomingStorefrontHost } from "./host-resolution";

assertServerRuntime("apps/storefront/src/lib/tenant/session-resolver");

import type { SsrShopperIdentity, SsrShopperSession } from "../auth/session-types";

export type { SsrShopperIdentity, SsrShopperSession };

export interface ResolveSsrSessionOptions {
  readonly headers: Headers;
  readonly resolvedHost?: string;
  readonly resolvedPort?: number | null;
  readonly scheme?: "http" | "https";
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
  readonly requestId?: string;
}

const SESSION_PATH = "/api/v1/auth/session";

function extractSafeShopperIdentity(payload: unknown): SsrShopperIdentity | null {
  if (!payload || typeof payload !== "object") {
    return null;
  }
  const session = payload as Partial<SessionResponse>;
  if (session.authenticated !== true || session.audience !== "SHOPPER") {
    return null;
  }
  const displayName =
    typeof session.displayName === "string" && session.displayName.trim().length > 0
      ? session.displayName.trim()
      : "Account";
  const emailMasked =
    typeof session.emailMasked === "string" && session.emailMasked.trim().length > 0
      ? session.emailMasked.trim()
      : null;
  const emailVerified = Boolean(session.emailVerified);

  return {
    displayName,
    emailMasked,
    emailVerified,
  };
}

/**
 * Resolves the shopper's SSR authentication state from incoming request cookies and
 * Spring Boot `GET /api/v1/auth/session` using `cache: "no-store"`.
 * Never serializes session tokens, user IDs, or CSRF tokens into client props.
 */
export async function resolveSsrShopperSession(
  options: ResolveSsrSessionOptions,
): Promise<SsrShopperSession> {
  assertServerRuntime("resolveSsrShopperSession");

  const rawCookieHeader = options.headers.get("cookie");
  if (!hasShopperSessionCookie(rawCookieHeader)) {
    return { status: "ANONYMOUS" };
  }

  const approvedCookie = buildApprovedShopperCookieHeader(rawCookieHeader);
  if (!approvedCookie) {
    return { status: "ANONYMOUS" };
  }

  const env = options.env ?? loadServerStorefrontEnv();
  let host = options.resolvedHost;
  let port = options.resolvedPort ?? null;

  if (!host) {
    const resolution = resolveIncomingStorefrontHost({
      headers: options.headers,
      trustForwardedHost: env.trustForwardedHost,
      trustedProxyHosts: env.trustedProxyHosts,
      baseDomain: env.baseDomain,
    });
    if (!resolution.ok) {
      return { status: "ANONYMOUS" };
    }
    host = resolution.host;
    port = resolution.port;
  }

  if (!env.internalHmacSecret) {
    return { status: "AUTH_UNAVAILABLE" };
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: "GET",
    requestUriPath: SESSION_PATH,
    host,
    nowMs: options.nowMs,
  });

  const hostWithPort = port ? `${host}:${port}` : host;
  const trustedHeaders = {
    ...signed.headers,
    "X-Internal-Tenant-Host": hostWithPort,
  };

  const client = createServerBackendClient({
    backendOrigin: env.backendOrigin,
    timeoutMs: env.requestTimeoutMs,
    requestId: options.requestId ?? crypto.randomUUID(),
    fetchImpl: options.fetchImpl,
  });

  try {
    const response = await client.requestJson<SessionResponse>(SESSION_PATH, {
      method: "GET",
      trustedInternalHeaders: trustedHeaders,
      trustedShopperCookie: approvedCookie,
      trustedForwardedProto: options.scheme ?? "http",
    });

    const shopper = extractSafeShopperIdentity(response.data);
    if (shopper) {
      return { status: "AUTHENTICATED", shopper };
    }
    return { status: "SESSION_EXPIRED" };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (error.status === 401) {
        return { status: "SESSION_EXPIRED" };
      }
      if (error.status === 403 || error.status === 404) {
        return { status: "ANONYMOUS" };
      }
      return { status: "AUTH_UNAVAILABLE" };
    }
    return { status: "AUTH_UNAVAILABLE" };
  }
}
