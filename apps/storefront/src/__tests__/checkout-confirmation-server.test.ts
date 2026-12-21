// @vitest-environment node

import { describe, expect, it, vi } from "vitest";
import type { OrderPlacementResponse } from "@commerceos/api-client";
import { resolveSsrOrderConfirmationStatus } from "../lib/checkout/checkout-server";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import { signInternalTenantHost } from "../lib/security/hmac";

const ORDER_ID = "88888888-8888-4888-8888-888888888888";
const TEST_SECRET = Buffer.from("0123456789abcdef0123456789abcdef").toString("base64");

function makeTestEnv(overrides: Partial<ServerStorefrontEnv> = {}): ServerStorefrontEnv {
  return {
    nodeEnv: "test",
    backendOrigin: "http://127.0.0.1:18085",
    internalHmacSecret: TEST_SECRET,
    baseDomain: "commerceos.local",
    trustForwardedHost: false,
    trustedProxyHosts: [],
    requestTimeoutMs: 5000,
    ...overrides,
  };
}

function makeOrder(overrides: Partial<OrderPlacementResponse> = {}): OrderPlacementResponse {
  return {
    orderId: ORDER_ID,
    orderNumber: "COS-2026-00081",
    ownershipType: "GUEST",
    status: "CONFIRMED",
    paymentMethod: "PREPAID",
    currency: "INR",
    subtotalPaise: 199900,
    discountPaise: 0,
    shippingPaise: 0,
    shippingDiscountPaise: 0,
    codFeePaise: 0,
    taxablePaise: 190381,
    cgstPaise: 4759,
    sgstPaise: 4760,
    utgstPaise: 0,
    igstPaise: 0,
    taxPaise: 9519,
    grandTotalPaise: 209419,
    idempotentReplay: false,
    guestAccessGranted: true,
    items: [],
    ...overrides,
  };
}

describe("Phase 8E.5 SSR order confirmation resolver (node)", () => {
  it("rejects malformed orderId without hitting backend", async () => {
    const fetchSpy = vi.fn();
    const res = await resolveSsrOrderConfirmationStatus({
      orderId: "not-a-uuid",
      headers: new Headers({ cookie: "cos_guest_order=abc" }),
      resolvedHost: "kitroom.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });
    expect(res).toEqual({ status: "INVALID_ORDER_ID" });
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("rejects anonymous visit with neither shopper nor guest-order cookie", async () => {
    const fetchSpy = vi.fn();
    const res = await resolveSsrOrderConfirmationStatus({
      orderId: ORDER_ID,
      headers: new Headers(),
      resolvedHost: "kitroom.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });
    expect(res).toEqual({ status: "UNAUTHORIZED" });
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("forwards HMAC-signed GET status with approved guest/shopper cookie only", async () => {
    const fetchSpy = vi.fn(
      async () =>
        new Response(JSON.stringify(makeOrder()), {
          status: 200,
          headers: { "content-type": "application/json" },
        }),
    );

    const res = await resolveSsrOrderConfirmationStatus({
      orderId: ORDER_ID,
      headers: new Headers({
        cookie: "cos_guest_order=guest-order-token-xyz; unrelated=drop-me",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: 3112,
      scheme: "http",
      nowMs: 1_760_000_000_000,
      env: makeTestEnv(),
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });

    expect(res.status).toBe("AUTHORIZED");
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    const [, reqInit] = fetchSpy.mock.calls[0] as unknown as [string, RequestInit];
    const hdrs = new Headers(reqInit.headers);
    expect(hdrs.get("cookie")).toBe("cos_guest_order=guest-order-token-xyz");
    expect(hdrs.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3112");

    const expectedSign = signInternalTenantHost({
      base64Secret: TEST_SECRET,
      method: "GET",
      requestUriPath: `/api/v1/checkout/orders/${ORDER_ID}/status`,
      host: "kitroom.commerceos.local",
      nowMs: 1_760_000_000_000,
    });
    expect(hdrs.get("x-internal-tenant-signature")).toBe(
      expectedSign.headers["X-Internal-Tenant-Signature"],
    );
  });

  it("maps cross-tenant or cross-session 403/404 responses to non-disclosing NOT_FOUND_OR_FORBIDDEN", async () => {
    const forbiddenFetch = vi.fn(
      async () =>
        new Response(JSON.stringify({ code: "ORDER_NOT_FOUND" }), {
          status: 404,
          headers: { "content-type": "application/json" },
        }),
    );
    const res = await resolveSsrOrderConfirmationStatus({
      orderId: ORDER_ID,
      headers: new Headers({ cookie: "cos_guest_order=other-guest-token" }),
      resolvedHost: "loomcraft.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: forbiddenFetch as unknown as typeof fetch,
    });
    expect(res).toEqual({ status: "NOT_FOUND_OR_FORBIDDEN" });
  });

  it("returns UNAVAILABLE on upstream 5xx outage", async () => {
    const outageFetch = vi.fn(
      async () =>
        new Response(JSON.stringify({ code: "SERVICE_UNAVAILABLE" }), {
          status: 503,
          headers: { "content-type": "application/json" },
        }),
    );
    const res = await resolveSsrOrderConfirmationStatus({
      orderId: ORDER_ID,
      headers: new Headers({ cookie: "cos_shopper=shopper-session-jwt" }),
      resolvedHost: "kitroom.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: outageFetch as unknown as typeof fetch,
    });
    expect(res).toEqual({ status: "UNAVAILABLE" });
  });
});
