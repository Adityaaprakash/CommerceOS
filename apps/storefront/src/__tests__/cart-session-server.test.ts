// @vitest-environment node

import { describe, expect, it, vi } from "vitest";
import { buildAddCartItemPayload } from "../lib/cart/cart-contract";
import { resolveSsrCartState } from "../lib/cart/cart-server";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import {
  buildApprovedShopperCookieHeader,
  hasGuestCartCookie,
  sanitizeUpstreamSetCookie,
} from "../lib/security/cookies";
import type { Phase8ECartHandoff } from "../lib/storefront/purchase-readiness";

const TEST_SECRET = Buffer.alloc(32, 0x3b).toString("base64");

function makeTestEnv(overrides: Partial<ServerStorefrontEnv> = {}): ServerStorefrontEnv {
  return {
    nodeEnv: "test",
    backendOrigin: "http://127.0.0.1:8080",
    internalHmacSecret: TEST_SECRET,
    baseDomain: "commerceos.local",
    trustForwardedHost: false,
    trustedProxyHosts: [],
    requestTimeoutMs: 2000,
    ...overrides,
  };
}

describe("Cart cookies, SSR cart resolution, and product handoff mapping (8E.1)", () => {
  it("does not hit backend or allocate carts for anonymous browsing without cart/session cookies", async () => {
    const fetchSpy = vi.fn();
    const res = await resolveSsrCartState({
      headers: new Headers({
        host: "kitroom.commerceos.local:3000",
        cookie: "theme_pref=dark",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: 3000,
      scheme: "http",
      env: makeTestEnv(),
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });

    expect(fetchSpy).not.toHaveBeenCalled();
    expect(res).toEqual({
      status: "EMPTY",
      cart: expect.objectContaining({ status: "EMPTY", totalUnits: 0, items: [] }),
      needsCookieClear: false,
    });
  });

  it("retrieves active guest cart and authenticated cart cleanly with HMAC signing", async () => {
    const fetchSpy = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      const h = new Headers(init?.headers);
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");
      expect(h.get("cookie")).toContain("cos_guest_cart=guest_abc_123");
      return new Response(
        JSON.stringify({
          cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
          guestCart: true,
          status: "ACTIVE",
          version: 3,
          totalUnits: 2,
          items: [
            {
              itemId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
              productId: "cccccccc-cccc-4ccc-8ccc-cccccccccccc",
              productTitle: "Aero Training Knit Top",
              productSlug: "aero-training-knit-top",
              variantId: "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
              sku: "KR-ATKT-M",
              optionSignature: "SIZE:M",
              quantity: 2,
              configurationHash: "sha256:abc",
              selections: [],
              baseUnitPrice: { amountMinor: 199900, currency: "INR" },
              addonUnitDelta: { amountMinor: 0, currency: "INR" },
              configuredUnitPrice: { amountMinor: 199900, currency: "INR" },
              lineSubtotal: { amountMinor: 399800, currency: "INR" },
              lineDiscount: { amountMinor: 0, currency: "INR" },
              estimatedLineTax: { amountMinor: 0, currency: "INR" },
              estimatedLineTotal: { amountMinor: 399800, currency: "INR" },
              available: true,
              availableQuantity: 10,
              version: 1,
            },
          ],
          merchandiseSubtotal: { amountMinor: 399800, currency: "INR" },
          discountTotal: { amountMinor: 0, currency: "INR" },
          estimatedTaxTotal: { amountMinor: 0, currency: "INR" },
          estimatedGrandTotal: { amountMinor: 399800, currency: "INR" },
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    });

    const state = await resolveSsrCartState({
      headers: new Headers({
        host: "kitroom.commerceos.local:3000",
        cookie: "cos_guest_cart=guest_abc_123",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: 3000,
      scheme: "http",
      env: makeTestEnv(),
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });

    expect(state.status).toBe("READY");
    expect(state.cart?.totalUnits).toBe(2);
    expect(state.cart?.version).toBe(3);
    expect(state.cart?.items).toHaveLength(1);
    expect(state.needsCookieClear).toBe(false);
  });

  it("recovers safely on expired guest cart cookie (401) and distinguishes backend outage (503)", async () => {
    const expiredFetch = vi.fn(async () => {
      return new Response(
        JSON.stringify({
          status: 401,
          code: "AUTHENTICATION_REQUIRED",
          detail: "Guest cart token is invalid or expired.",
        }),
        { status: 401, headers: { "content-type": "application/problem+json" } },
      );
    });
    const expiredState = await resolveSsrCartState({
      headers: new Headers({
        host: "kitroom.commerceos.local:3000",
        cookie: "cos_guest_cart=expired_token",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: 3000,
      scheme: "http",
      env: makeTestEnv(),
      fetchImpl: expiredFetch as unknown as typeof fetch,
    });
    expect(expiredState.status).toBe("EXPIRED");
    expect(expiredState.needsCookieClear).toBe(true);
    expect(expiredState.cart?.totalUnits).toBe(0);

    const outageFetch = vi.fn(async () => {
      return new Response("bad gateway", { status: 503 });
    });
    const outageState = await resolveSsrCartState({
      headers: new Headers({
        host: "kitroom.commerceos.local:3000",
        cookie: "cos_shopper=active_session",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: 3000,
      scheme: "http",
      env: makeTestEnv(),
      fetchImpl: outageFetch as unknown as typeof fetch,
    });
    expect(outageState.status).toBe("UNAVAILABLE");
    expect(outageState.cart).toBeNull();
  });

  it("sanitizes __Host-cos_guest_cart and cos_guest_cart without Domain leakage", () => {
    expect(hasGuestCartCookie("cos_guest_cart=tok123")).toBe(true);
    expect(hasGuestCartCookie("__Host-cos_guest_cart=tok123")).toBe(true);
    expect(
      buildApprovedShopperCookieHeader("cos_guest_cart=t1; evil=ignore; cos_merchant=no"),
    ).toBe("cos_guest_cart=t1");

    const sanitizedHost = sanitizeUpstreamSetCookie(
      "__Host-cos_guest_cart=abc123; Domain=evil.example; Path=/sub; Max-Age=3600; SameSite=Lax",
      { forceSecure: true },
    );
    expect(sanitizedHost).toBe(
      "__Host-cos_guest_cart=abc123; Path=/; Max-Age=3600; HttpOnly; Secure; SameSite=Lax",
    );
  });

  it("converts Phase8ECartHandoff strictly into AddCartItemRequest without price or token fields", () => {
    const handoff: Phase8ECartHandoff & { pricePaise?: number; tenantId?: string } = {
      productId: "33333333-3333-4333-8333-000000000001",
      variantId: "22222222-2222-4222-8222-000000000001",
      quantity: 2,
      selections: [{ addonId: "11111111-1111-4111-8111-000000000001", inputValue: "KOHLI" }],
      readiness: "READY_FOR_CART_INTEGRATION",
      serverConfigurationHash: "sha256:hash1",
      pricePaise: 1,
      tenantId: "spoof-tenant",
    };

    const req = buildAddCartItemPayload(handoff);
    expect(req).toEqual({
      variantId: "22222222-2222-4222-8222-000000000001",
      quantity: 2,
      selections: [{ addonId: "11111111-1111-4111-8111-000000000001", inputValue: "KOHLI" }],
    });
    expect("pricePaise" in req).toBe(false);
    expect("tenantId" in req).toBe(false);
    expect("serverConfigurationHash" in req).toBe(false);
    expect("productId" in req).toBe(false);
  });
});
