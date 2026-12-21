import crypto from "node:crypto";
import type { CartResponse } from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import {
  buildApprovedShopperCookieHeader,
  hasAnyCartRelevantCookie,
  hasGuestCartCookie,
} from "../security/cookies";
import { signInternalTenantHost } from "../security/hmac";
import { resolveIncomingStorefrontHost } from "../tenant/host-resolution";
import {
  EMPTY_CART_BOOTSTRAP,
  EMPTY_CART_SNAPSHOT,
  adaptCartResponse,
  classifyCartStatus,
  type CartBootstrapState,
} from "./cart-contract";

assertServerRuntime("apps/storefront/src/lib/cart/cart-server");

const CART_PATH = "/api/v1/cart";

export interface ResolveSsrCartOptions {
  readonly headers: Headers;
  readonly resolvedHost?: string;
  readonly resolvedPort?: number | null;
  readonly scheme?: "http" | "https";
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
  readonly requestId?: string;
}

/**
 * Resolves the storefront's SSR cart snapshot without allocating a persistent cart on anonymous
 * browsing. When neither shopper session nor guest cart cookie exists, immediately returns an
 * empty snapshot with zero backend mutations.
 */
export async function resolveSsrCartState(
  options: ResolveSsrCartOptions,
): Promise<CartBootstrapState> {
  assertServerRuntime("resolveSsrCartState");

  const rawCookieHeader = options.headers.get("cookie");
  if (!hasAnyCartRelevantCookie(rawCookieHeader)) {
    return EMPTY_CART_BOOTSTRAP;
  }

  const approvedCookie = buildApprovedShopperCookieHeader(rawCookieHeader);
  if (!approvedCookie) {
    return EMPTY_CART_BOOTSTRAP;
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
      return EMPTY_CART_BOOTSTRAP;
    }
    host = resolution.host;
    port = resolution.port;
  }

  if (!env.internalHmacSecret) {
    return {
      status: "UNAVAILABLE",
      cart: null,
      needsCookieClear: false,
    };
  }

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: "GET",
    requestUriPath: CART_PATH,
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
    const response = await client.requestJson<CartResponse>(CART_PATH, {
      method: "GET",
      trustedInternalHeaders: trustedHeaders,
      trustedShopperCookie: approvedCookie,
      trustedForwardedProto: options.scheme ?? "http",
    });

    const snapshot = adaptCartResponse(response.data);
    return {
      status: classifyCartStatus(snapshot),
      cart: snapshot,
      needsCookieClear: false,
    };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (error.status === 401) {
        return {
          status: "EXPIRED",
          cart: EMPTY_CART_SNAPSHOT,
          needsCookieClear: hasGuestCartCookie(rawCookieHeader),
        };
      }
      if (error.status === 403 || error.status === 404) {
        return EMPTY_CART_BOOTSTRAP;
      }
    }
    return {
      status: "UNAVAILABLE",
      cart: null,
      needsCookieClear: false,
    };
  }
}
