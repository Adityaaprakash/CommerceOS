import crypto from "node:crypto";
import type {
  CustomerAddressListResponse,
  CustomerProfileResponse,
  OrderPlacementResponse,
} from "@commerceos/api-client";
import { StorefrontApiError } from "../api/errors";
import type { SsrShopperSession } from "../auth/session-types";
import { createServerBackendClient } from "../api/server-client";
import {
  assertServerRuntime,
  loadServerStorefrontEnv,
  type ServerStorefrontEnv,
} from "../config/env.server";
import {
  buildApprovedShopperCookieHeader,
  hasGuestOrderCookie,
  hasShopperSessionCookie,
} from "../security/cookies";
import { signInternalTenantHost } from "../security/hmac";
import type { AuthenticatedCheckoutAccountState } from "./checkout-contract";
import { normalizeUuidParam } from "./payment-contract";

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

export type SsrOrderConfirmationResult =
  | { readonly status: "AUTHORIZED"; readonly order: OrderPlacementResponse }
  | { readonly status: "INVALID_ORDER_ID" }
  | { readonly status: "UNAUTHORIZED" }
  | { readonly status: "NOT_FOUND_OR_FORBIDDEN" }
  | { readonly status: "UNAVAILABLE" };

export interface ResolveSsrOrderConfirmationOptions {
  readonly orderId: string | string[] | null | undefined;
  readonly headers: Headers;
  readonly resolvedHost: string;
  readonly resolvedPort?: number | null;
  readonly scheme?: "http" | "https";
  readonly env?: ServerStorefrontEnv;
  readonly fetchImpl?: typeof fetch;
  readonly nowMs?: number;
}

/**
 * Resolves authoritative order confirmation state server-side via HMAC-signed GET status,
 * requiring either a valid shopper session cookie or a guest order access cookie (`cos_guest_order`).
 * Never trusts URL payment flags without querying the backend and reveals zero cross-tenant/session PII.
 */
export async function resolveSsrOrderConfirmationStatus(
  options: ResolveSsrOrderConfirmationOptions,
): Promise<SsrOrderConfirmationResult> {
  assertServerRuntime("resolveSsrOrderConfirmationStatus");

  const normalizedOrderId = normalizeUuidParam(options.orderId);
  if (!normalizedOrderId) {
    return { status: "INVALID_ORDER_ID" };
  }

  const rawCookie = options.headers.get("cookie");
  if (!hasShopperSessionCookie(rawCookie) && !hasGuestOrderCookie(rawCookie)) {
    return { status: "UNAUTHORIZED" };
  }

  const approvedCookie = buildApprovedShopperCookieHeader(rawCookie);
  if (!approvedCookie) {
    return { status: "UNAUTHORIZED" };
  }

  const env = options.env ?? loadServerStorefrontEnv();
  if (!env.internalHmacSecret) {
    return { status: "UNAVAILABLE" };
  }

  const hostWithPort = options.resolvedPort
    ? `${options.resolvedHost}:${options.resolvedPort}`
    : options.resolvedHost;
  const statusPath = `/api/v1/checkout/orders/${normalizedOrderId}/status`;

  const client = createServerBackendClient({
    backendOrigin: env.backendOrigin,
    timeoutMs: env.requestTimeoutMs,
    requestId: crypto.randomUUID(),
    fetchImpl: options.fetchImpl,
  });

  const signed = signInternalTenantHost({
    base64Secret: env.internalHmacSecret,
    method: "GET",
    requestUriPath: statusPath,
    host: options.resolvedHost,
    nowMs: options.nowMs,
  });

  try {
    const res = await client.requestJson<OrderPlacementResponse>(statusPath, {
      method: "GET",
      trustedInternalHeaders: {
        ...signed.headers,
        "X-Internal-Tenant-Host": hostWithPort,
      },
      trustedShopperCookie: approvedCookie,
      trustedForwardedProto: options.scheme ?? "http",
    });
    if (!res.data?.orderId) {
      return { status: "UNAVAILABLE" };
    }
    return { status: "AUTHORIZED", order: res.data };
  } catch (error) {
    if (error instanceof StorefrontApiError) {
      if (error.status === 401) {
        return { status: "UNAUTHORIZED" };
      }
      if (error.status === 403 || error.status === 404) {
        return { status: "NOT_FOUND_OR_FORBIDDEN" };
      }
    }
    return { status: "UNAVAILABLE" };
  }
}
