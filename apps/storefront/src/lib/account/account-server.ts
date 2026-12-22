import crypto from "node:crypto";
import { redirect } from "next/navigation";
import type {
  CustomerAddressListResponse,
  CustomerAddressResponse,
  CustomerProfileResponse,
  StorefrontConfigResponse,
} from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import { createServerBackendClient } from "../api/server-client";
import { buildLoginUrlWithNext } from "../auth/auth-redirects";
import type { SsrShopperSession } from "../auth/session-types";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { buildApprovedShopperCookieHeader } from "../security/cookies";
import { signInternalTenantHost } from "../security/hmac";
import { resolveStorefrontShellContext } from "../storefront/ssr-shell";

assertServerRuntime("apps/storefront/src/lib/account/account-server");

const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export interface AuthenticatedAccountContext {
  readonly status: "AUTHENTICATED";
  readonly host: string;
  readonly port: number | null;
  readonly scheme: "http" | "https";
  readonly config: StorefrontConfigResponse;
  readonly session: Extract<SsrShopperSession, { status: "AUTHENTICATED" }>;
  readonly approvedCookie: string;
  readonly env: ServerStorefrontEnv;
}

export type AccountShellGuardResult =
  | AuthenticatedAccountContext
  | { readonly status: "UNAVAILABLE" }
  | { readonly status: "UPSTREAM_ERROR" }
  | {
      readonly status: "AUTH_UNAVAILABLE";
      readonly host: string;
      readonly config: StorefrontConfigResponse;
      readonly session: SsrShopperSession;
    };

/**
 * Guards protected `/account/**` SSR pages before any private profile or address data is fetched.
 * Unauthenticated or expired sessions are redirected directly to `/auth/login?next=...` so zero
 * private HTML or RSC payloads are ever serialized.
 */
export async function requireAuthenticatedAccountShell(
  requestHeaders: Headers,
  currentPathname: string,
): Promise<AccountShellGuardResult> {
  assertServerRuntime("requireAuthenticatedAccountShell");

  const shell = await resolveStorefrontShellContext(requestHeaders);
  if (shell.status === "UNAVAILABLE") {
    return { status: "UNAVAILABLE" };
  }
  if (shell.status === "UPSTREAM_ERROR") {
    return { status: "UPSTREAM_ERROR" };
  }

  if (shell.session.status === "SESSION_EXPIRED") {
    const loginUrl = buildLoginUrlWithNext(currentPathname);
    const sep = loginUrl.includes("?") ? "&" : "?";
    redirect(`${loginUrl}${sep}reason=expired`);
  }
  if (shell.session.status === "ANONYMOUS") {
    redirect(buildLoginUrlWithNext(currentPathname));
  }
  if (shell.session.status === "AUTH_UNAVAILABLE") {
    return {
      status: "AUTH_UNAVAILABLE",
      host: shell.host,
      config: shell.config,
      session: shell.session,
    };
  }

  const approvedCookie = buildApprovedShopperCookieHeader(requestHeaders.get("cookie"));
  if (!approvedCookie) {
    redirect(buildLoginUrlWithNext(currentPathname));
  }

  return {
    status: "AUTHENTICATED",
    host: shell.host,
    port: shell.port,
    scheme: shell.scheme,
    config: shell.config,
    session: shell.session,
    approvedCookie,
    env: loadServerStorefrontEnv(),
  };
}

export type SsrAccountResourceResult<T> =
  | { readonly status: "OK"; readonly data: T }
  | { readonly status: "UNAUTHORIZED" }
  | { readonly status: "NOT_FOUND" }
  | { readonly status: "UNAVAILABLE" };

async function signedAccountGet<T>(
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

export function fetchSsrAccountProfile(
  ctx: AuthenticatedAccountContext,
  fetchImpl?: typeof fetch,
): Promise<SsrAccountResourceResult<CustomerProfileResponse>> {
  return signedAccountGet<CustomerProfileResponse>(ctx, "/api/v1/account/profile", fetchImpl);
}

export function fetchSsrAccountAddresses(
  ctx: AuthenticatedAccountContext,
  fetchImpl?: typeof fetch,
): Promise<SsrAccountResourceResult<CustomerAddressListResponse>> {
  return signedAccountGet<CustomerAddressListResponse>(ctx, "/api/v1/account/addresses", fetchImpl);
}

export async function fetchSsrAccountAddress(
  ctx: AuthenticatedAccountContext,
  rawAddressId: string,
  fetchImpl?: typeof fetch,
): Promise<SsrAccountResourceResult<CustomerAddressResponse>> {
  const normalized = rawAddressId.trim().toLowerCase();
  if (!UUID_RE.test(normalized)) {
    return { status: "NOT_FOUND" };
  }
  return signedAccountGet<CustomerAddressResponse>(
    ctx,
    `/api/v1/account/addresses/${normalized}`,
    fetchImpl,
  );
}
