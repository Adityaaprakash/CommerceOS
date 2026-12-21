import crypto from "node:crypto";
import type { CustomerAddressListResponse, CustomerProfileResponse } from "@commerceos/api-client";
import type { SsrShopperSession } from "../auth/session-types";
import { createServerBackendClient } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import { buildApprovedShopperCookieHeader } from "../security/cookies";
import { signInternalTenantHost } from "../security/hmac";
import type { AuthenticatedCheckoutAccountState } from "./checkout-contract";

assertServerRuntime("apps/storefront/src/lib/checkout/checkout-server");

const PROFILE_PATH = "/api/v1/account/profile";
const ADDRESSES_PATH = "/api/v1/account/addresses";

const GUEST_ACCOUNT_STATE: AuthenticatedCheckoutAccountState = {
  authenticated: false,
  profile: null,
  addresses: [],
  selectedAddressId: null,
};

export interface ResolveSsrCheckoutAccountOptions {
  readonly session: SsrShopperSession;
  readonly headers: Headers;
  readonly resolvedHost: string;
  readonly resolvedPort?: number | null;
  readonly scheme?: "http" | "https";
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
}

/**
 * Resolves profile and saved delivery addresses ONLY for already-authenticated shoppers.
 * Anonymous guests incur zero account backend calls and stay completely guest-first.
 */
export async function resolveSsrCheckoutAccountState(
  options: ResolveSsrCheckoutAccountOptions,
): Promise<AuthenticatedCheckoutAccountState> {
  assertServerRuntime("resolveSsrCheckoutAccountState");

  if (options.session.status !== "AUTHENTICATED") {
    return GUEST_ACCOUNT_STATE;
  }

  const approvedCookie = buildApprovedShopperCookieHeader(options.headers.get("cookie"));
  if (!approvedCookie) {
    return GUEST_ACCOUNT_STATE;
  }

  const env = options.env ?? loadServerStorefrontEnv();
  if (!env.internalHmacSecret) {
    return {
      authenticated: true,
      profile: null,
      addresses: [],
      selectedAddressId: null,
    };
  }

  const hostWithPort = options.resolvedPort
    ? `${options.resolvedHost}:${options.resolvedPort}`
    : options.resolvedHost;

  const client = createServerBackendClient({
    backendOrigin: env.backendOrigin,
    timeoutMs: env.requestTimeoutMs,
    requestId: crypto.randomUUID(),
    fetchImpl: options.fetchImpl,
  });

  const signGet = (path: string) => {
    const signed = signInternalTenantHost({
      base64Secret: env.internalHmacSecret!,
      method: "GET",
      requestUriPath: path,
      host: options.resolvedHost,
      nowMs: options.nowMs,
    });
    return {
      ...signed.headers,
      "X-Internal-Tenant-Host": hostWithPort,
    };
  };

  const [profileRes, addressesRes] = await Promise.allSettled([
    client.requestJson<CustomerProfileResponse>(PROFILE_PATH, {
      method: "GET",
      trustedInternalHeaders: signGet(PROFILE_PATH),
      trustedShopperCookie: approvedCookie,
      trustedForwardedProto: options.scheme ?? "http",
    }),
    client.requestJson<CustomerAddressListResponse>(ADDRESSES_PATH, {
      method: "GET",
      trustedInternalHeaders: signGet(ADDRESSES_PATH),
      trustedShopperCookie: approvedCookie,
      trustedForwardedProto: options.scheme ?? "http",
    }),
  ]);

  const profile = profileRes.status === "fulfilled" ? profileRes.value.data : null;
  const addresses =
    addressesRes.status === "fulfilled" && Array.isArray(addressesRes.value.data.items)
      ? addressesRes.value.data.items
      : [];
  const defaultAddress = addresses.find((a) => a.defaultFlag) ?? addresses[0] ?? null;

  return {
    authenticated: true,
    profile,
    addresses,
    selectedAddressId: defaultAddress?.id ?? null,
  };
}
