// @vitest-environment node

import { describe, expect, it, vi } from "vitest";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import { stripSpoofedInternalHeaders } from "../lib/security/headers";
import { verifyInternalTenantHostSignature } from "../lib/security/hmac";
import { handleStorefrontBffRequest } from "../lib/tenant/bff-proxy";
import { resolveStorefrontBootstrap } from "../lib/tenant/bootstrap";
import { normalizeStorefrontHostHeader } from "../lib/tenant/host-normalization";
import { resolveIncomingStorefrontHost } from "../lib/tenant/host-resolution";

const TEST_SECRET = Buffer.alloc(32, 0x5a).toString("base64");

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

describe("Host normalization and trusted ingress resolution (8A.3)", () => {
  it("normalizes uppercase, ports, and IDN punycode matching backend rules and rejects invalid hosts", () => {
    expect(normalizeStorefrontHostHeader("KITROOM.commerceos.local:3000")).toEqual({
      host: "kitroom.commerceos.local",
      port: 3000,
    });
    expect(normalizeStorefrontHostHeader("bücher.example").host).toBe("xn--bcher-kva.example");

    for (const invalid of [
      "",
      "localhost",
      "127.0.0.1",
      "kitroom.commerceos.local.",
      ".kitroom.commerceos.local",
      "kitroom.commerceos.local, evil.example",
      "https://kitroom.commerceos.local",
      "kitroom.123",
      "bad_host.commerceos.local",
    ]) {
      expect(
        () => normalizeStorefrontHostHeader(invalid),
        `Expected ${invalid} to throw`,
      ).toThrow();
    }
  });

  it("ignores untrusted X-Forwarded-Host and rejects client X-Tenant-Id overrides", () => {
    const headersUntrusted = new Headers({
      host: "kitroom.commerceos.local:3000",
      "x-forwarded-host": "loomcraft.commerceos.local",
    });
    const res = resolveIncomingStorefrontHost({
      headers: headersUntrusted,
      trustForwardedHost: false,
      baseDomain: "commerceos.local",
    });
    expect(res).toEqual({
      ok: true,
      host: "kitroom.commerceos.local",
      port: 3000,
      source: "host",
    });

    const headersWrongProxy = new Headers({
      host: "kitroom.commerceos.local",
      "x-forwarded-host": "loomcraft.commerceos.local",
      "x-real-ip": "198.51.100.99",
    });
    const resWrongProxy = resolveIncomingStorefrontHost({
      headers: headersWrongProxy,
      trustForwardedHost: true,
      trustedProxyHosts: ["10.0.0.10"],
      baseDomain: "commerceos.local",
    });
    expect(resWrongProxy).toEqual({
      ok: true,
      host: "kitroom.commerceos.local",
      port: null,
      source: "host",
    });

    const headersTenantOverride = new Headers({
      host: "kitroom.commerceos.local",
      "X-Tenant-Id": "00000000-0000-0000-0000-000000000999",
    });
    expect(
      resolveIncomingStorefrontHost({
        headers: headersTenantOverride,
        trustForwardedHost: false,
      }),
    ).toEqual({ ok: false, reason: "TENANT_OVERRIDE_REJECTED" });
  });

  it("strips spoofed internal and auth headers regardless of casing", () => {
    const incoming = new Headers({
      "X-Internal-Tenant-Host": "evil.example",
      "x-internal-TENANT-signature": "deadbeef",
      "X-INTERNAL-TENANT-TIMESTAMP": "1700000000",
      "x-Tenant-Id": "spoof",
      "X-Forwarded-Host": "evil.example",
      Cookie: "cos_shopper=secret",
      Authorization: "Bearer token",
      Accept: "application/json",
      "Accept-Language": "en-IN",
    });
    const cleaned = stripSpoofedInternalHeaders(incoming);
    expect(cleaned.get("x-internal-tenant-host")).toBeNull();
    expect(cleaned.get("x-internal-tenant-signature")).toBeNull();
    expect(cleaned.get("x-internal-tenant-timestamp")).toBeNull();
    expect(cleaned.get("x-tenant-id")).toBeNull();
    expect(cleaned.get("x-forwarded-host")).toBeNull();
    expect(cleaned.get("cookie")).toBeNull();
    expect(cleaned.get("authorization")).toBeNull();
    expect(cleaned.get("accept")).toBe("application/json");
    expect(cleaned.get("accept-language")).toBe("en-IN");
  });
});

describe("Restricted BFF proxy security and SSRF protection (8A.3)", () => {
  it("strips browser internal headers, signs fresh HMAC headers, and enforces no-store", async () => {
    const nowMs = 1700000000_000;
    const fakeFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      expect(url).toBe("http://127.0.0.1:8080/api/v1/storefront/products?q=matchday&sort=NEWEST");
      expect(init?.cache).toBe("no-store");
      expect(init?.redirect).toBe("manual");

      const h = new Headers(init?.headers);
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");
      expect(h.get("x-internal-tenant-signature")).not.toBe("spoofed-sig");
      expect(h.get("cookie")).toBeNull();
      expect(h.get("authorization")).toBeNull();

      const valid = verifyInternalTenantHostSignature({
        base64Secret: TEST_SECRET,
        method: "GET",
        requestUriPath: "/api/v1/storefront/products",
        rawHost: h.get("x-internal-tenant-host")!,
        rawTimestamp: h.get("x-internal-tenant-timestamp")!,
        rawSignature: h.get("x-internal-tenant-signature")!,
        nowMs,
      });
      expect(valid).toBe(true);

      return new Response(JSON.stringify({ items: [], nextCursor: null, hasNext: false }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    });

    const req = new Request(
      "http://kitroom.commerceos.local:3000/api/v1/storefront/products?q=matchday&sort=NEWEST",
      {
        method: "GET",
        headers: {
          host: "kitroom.commerceos.local:3000",
          "X-Internal-Tenant-Host": "attacker.example",
          "X-Internal-Tenant-Signature": "spoofed-sig",
          Cookie: "session=hijack",
          Authorization: "Bearer evil",
        },
      },
    );

    const res = await handleStorefrontBffRequest(req, ["v1", "storefront", "products"], {
      env: makeTestEnv(),
      fetchImpl: fakeFetch as unknown as typeof fetch,
      nowMs,
    });

    expect(res.status).toBe(200);
    expect(res.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    expect(res.headers.get("vary")).toBe("Host, Cookie");
  });

  it("rejects disallowed routes, methods, encoded traversal, tenant overrides, and redirects", async () => {
    const fetchSpy = vi.fn();
    const deps = { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch };

    // Unsupported methods
    const postRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/storefront/config", {
        method: "POST",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "storefront", "config"],
      deps,
    );
    expect(postRes.status).toBe(405);

    // Merchant, platform, internal, webhook, actuator, unapproved auth/payment, and Phase 8F paths rejected
    for (const segments of [
      ["v1", "merchant", "orders"],
      ["v1", "platform", "tenants"],
      ["v1", "internal", "domains"],
      ["v1", "webhooks", "commerce-payments", "razorpay"],
      ["actuator", "health"],
      ["v1", "auth", "mfa", "enroll"],
      ["v1", "checkout", "orders", "00000000-0000-4000-8000-000000000001"],
      ["v1", "account", "returns", "orders", "00000000-0000-4000-8000-000000000001"],
      ["v1", "account", "privacy-requests"],
      ["v1", "payments", "intent"],
    ]) {
      const r = await handleStorefrontBffRequest(
        new Request(`http://kitroom.commerceos.local/api/${segments.join("/")}`, {
          method: "GET",
          headers: { host: "kitroom.commerceos.local" },
        }),
        segments,
        deps,
      );
      expect(r.status).toBe(403);
    }

    // Wrong methods on authorized 8E.3, 8E.4, 8E.5, 8F.1 & 8F.2 routes -> 405
    for (const segments of [
      ["v1", "auth", "register"],
      ["v1", "cart", "merge"],
      ["v1", "checkout", "quote"],
      ["v1", "checkout", "orders"],
      ["v1", "checkout", "orders", "00000000-0000-4000-8000-000000000001", "payment-attempts"],
      ["v1", "payments", "verify"],
      ["v1", "payments", "callback", "00000000-0000-4000-8000-000000000001"],
      ["v1", "cart", "coupon"],
    ]) {
      const methodRes = await handleStorefrontBffRequest(
        new Request(`http://kitroom.commerceos.local/api/${segments.join("/")}`, {
          method: "GET",
          headers: { host: "kitroom.commerceos.local" },
        }),
        segments,
        deps,
      );
      expect(methodRes.status).toBe(405);
    }

    const invalidCallbackUuid = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/payments/callback/bad-uuid", {
        method: "POST",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "payments", "callback", "bad-uuid"],
      deps,
    );
    expect(invalidCallbackUuid.status).toBe(400);

    const postStatusRes = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local/api/v1/checkout/orders/00000000-0000-4000-8000-000000000001/status",
        {
          method: "POST",
          headers: { host: "kitroom.commerceos.local" },
        },
      ),
      ["v1", "checkout", "orders", "00000000-0000-4000-8000-000000000001", "status"],
      deps,
    );
    expect(postStatusRes.status).toBe(405);

    const invalidOrderStatusId = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/checkout/orders/not-a-uuid/status", {
        method: "GET",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "checkout", "orders", "not-a-uuid", "status"],
      deps,
    );
    expect(invalidOrderStatusId.status).toBe(400);

    // Wrong method on approved auth route -> 405
    const getLoginRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/auth/login", {
        method: "GET",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "auth", "login"],
      deps,
    );
    expect(getLoginRes.status).toBe(405);

    // Encoded traversal / arbitrary destination rejected
    const travRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/storefront/pages/%2e%2e", {
        method: "GET",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "storefront", "pages", "%2e%2e"],
      deps,
    );
    expect(travRes.status).toBe(400);

    // Query tenantId override rejected
    const tenantQueryRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/storefront/products?tenantId=abc", {
        method: "GET",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "storefront", "products"],
      deps,
    );
    expect(tenantQueryRes.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Unsafe upstream 302 redirect rejected without following
    const redirectFetch = vi.fn(async () => {
      return new Response(null, {
        status: 302,
        headers: { location: "https://evil.example/phish" },
      });
    });
    const redirectRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/storefront/config", {
        method: "GET",
        headers: { host: "kitroom.commerceos.local" },
      }),
      ["v1", "storefront", "config"],
      { env: makeTestEnv(), fetchImpl: redirectFetch as unknown as typeof fetch },
    );
    expect(redirectRes.status).toBe(502);
    expect(await redirectRes.text()).not.toContain(TEST_SECRET);
  });

  it("isolates concurrent two-tenant, unknown-domain, and unpublished-storefront requests", async () => {
    const fakeFetch = vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      const h = new Headers(init?.headers);
      const tenantHost = h.get("x-internal-tenant-host");
      // Simulate variable latency so Loomcraft finishes before Kitroom
      const delayMs = tenantHost === "kitroom.commerceos.local" ? 25 : 5;
      await new Promise((r) => setTimeout(r, delayMs));

      if (tenantHost === "kitroom.commerceos.local") {
        return new Response(
          JSON.stringify({
            merchant: { slug: "kitroom", displayName: "Kitroom" },
            theme: {
              id: "1",
              presetCode: "EDITORIAL_DEFAULT",
              revision: 1,
              settings: {
                brandName: "Kitroom",
                accentColor: "#171717",
                onAccentColor: "#FFFFFF",
                fontPreset: "GEIST",
                layoutPreset: "EDITORIAL",
                navigation: [],
                footer: { tagline: "", showPolicyLinks: true },
              },
            },
            publishedPageSlugs: [],
            categories: [],
            filterableAttributes: [],
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }

      if (tenantHost === "loomcraft.commerceos.local") {
        return new Response(
          JSON.stringify({
            merchant: { slug: "loomcraft", displayName: "Loomcraft Goods" },
            theme: {
              id: "2",
              presetCode: "WARM_CRAFT",
              revision: 1,
              settings: {
                brandName: "Loomcraft Goods",
                accentColor: "#0F4C5C",
                onAccentColor: "#FFFFFF",
                fontPreset: "INTER",
                layoutPreset: "SHOWCASE",
                navigation: [],
                footer: { tagline: "", showPolicyLinks: true },
              },
            },
            publishedPageSlugs: [],
            categories: [],
            filterableAttributes: [],
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }

      return new Response(
        JSON.stringify({
          status: 403,
          code: "TENANCY_NOT_RESOLVED",
          title: "Not resolved",
          detail: "Storefront has not been published for live access.",
        }),
        { status: 403, headers: { "content-type": "application/json" } },
      );
    });

    const env = makeTestEnv();
    const [kitroomRes, loomcraftRes, unknownRes, unpublishedRes] = await Promise.all([
      resolveStorefrontBootstrap({
        headers: new Headers({ host: "kitroom.commerceos.local" }),
        env,
        fetchImpl: fakeFetch as unknown as typeof fetch,
      }),
      resolveStorefrontBootstrap({
        headers: new Headers({ host: "loomcraft.commerceos.local" }),
        env,
        fetchImpl: fakeFetch as unknown as typeof fetch,
      }),
      resolveStorefrontBootstrap({
        headers: new Headers({ host: "unknown.commerceos.local" }),
        env,
        fetchImpl: fakeFetch as unknown as typeof fetch,
      }),
      resolveStorefrontBootstrap({
        headers: new Headers({ host: "draft-store.commerceos.local" }),
        env,
        fetchImpl: fakeFetch as unknown as typeof fetch,
      }),
    ]);

    expect(kitroomRes.status).toBe("PUBLISHED");
    if (kitroomRes.status === "PUBLISHED") {
      expect(kitroomRes.config.merchant?.displayName).toBe("Kitroom");
      expect(kitroomRes.host).toBe("kitroom.commerceos.local");
    }

    expect(loomcraftRes.status).toBe("PUBLISHED");
    if (loomcraftRes.status === "PUBLISHED") {
      expect(loomcraftRes.config.merchant?.displayName).toBe("Loomcraft Goods");
      expect(loomcraftRes.host).toBe("loomcraft.commerceos.local");
    }

    expect(unknownRes).toEqual({ status: "UNAVAILABLE", reason: "UNKNOWN_OR_UNPUBLISHED" });
    expect(unpublishedRes).toEqual({ status: "UNAVAILABLE", reason: "UNKNOWN_OR_UNPUBLISHED" });
  });

  it("permits same-origin configuration preview POST with bounded JSON and preserves 422 violations", async () => {
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(String(input)).toBe(
        "http://127.0.0.1:8080/api/v1/storefront/products/aero-training-knit-top/configuration/preview",
      );
      expect(init?.method).toBe("POST");
      const h = new Headers(init?.headers);
      expect(h.get("cookie")).toBeNull();
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");
      return new Response(
        JSON.stringify({
          status: 422,
          code: "VALIDATION_FAILED",
          detail: "Validation failed",
          violations: [
            {
              pointer: "/selections/0/inputValue",
              code: "DISALLOWED_CHARACTERS",
              message: "Bad char",
            },
          ],
        }),
        { status: 422, headers: { "content-type": "application/problem+json" } },
      );
    });

    const crossOrigin = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/storefront/products/aero-training-knit-top/configuration/preview",
        {
          method: "POST",
          headers: {
            host: "kitroom.commerceos.local:3000",
            origin: "https://evil.example",
            "content-type": "application/json",
          },
          body: JSON.stringify({ variantId: "11111111-1111-4111-8111-111111111111", quantity: 1 }),
        },
      ),
      ["v1", "storefront", "products", "aero-training-knit-top", "configuration", "preview"],
      { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch },
    );
    expect(crossOrigin.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    const sameOrigin422 = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/storefront/products/aero-training-knit-top/configuration/preview",
        {
          method: "POST",
          headers: {
            host: "kitroom.commerceos.local:3000",
            origin: "http://kitroom.commerceos.local:3000",
            "content-type": "application/json",
            cookie: "cos_shopper_session=should-not-forward",
          },
          body: JSON.stringify({
            variantId: "11111111-1111-4111-8111-111111111111",
            quantity: 1,
            selections: [],
          }),
        },
      ),
      ["v1", "storefront", "products", "aero-training-knit-top", "configuration", "preview"],
      { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch },
    );
    expect(sameOrigin422.status).toBe(422);
    const body = (await sameOrigin422.json()) as { violations?: Array<{ pointer: string }> };
    expect(body.violations?.[0]?.pointer).toBe("/selections/0/inputValue");
  });

  it("allows storefront serviceability GET with postalCode only and preserves 422/409 responses", async () => {
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input));
      expect(url.origin).toBe("http://127.0.0.1:8080");
      expect(url.pathname).toBe("/api/v1/storefront/serviceability");
      expect(init?.method).toBe("GET");
      const h = new Headers(init?.headers);
      expect(h.get("cookie")).toBeNull();
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");
      expect(h.get("x-internal-tenant-signature")).toBeTruthy();

      const pin = url.searchParams.get("postalCode");
      if (pin === "560001") {
        return new Response(
          JSON.stringify({ postalCode: "560001", serviceable: true, codAvailable: true }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (pin === "012345") {
        return new Response(
          JSON.stringify({ status: 422, code: "INVALID_POSTAL_CODE", detail: "Invalid PIN." }),
          { status: 422, headers: { "content-type": "application/problem+json" } },
        );
      }
      return new Response(
        JSON.stringify({
          status: 409,
          code: "SHIPPING_NOT_CONFIGURED",
          detail: "Merchant has not configured shipping zones.",
        }),
        { status: 409, headers: { "content-type": "application/problem+json" } },
      );
    });

    const okRes = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/storefront/serviceability?postalCode=560001",
        {
          method: "GET",
          headers: {
            host: "kitroom.commerceos.local:3000",
            cookie: "cos_shopper_session=must-not-forward",
          },
        },
      ),
      ["v1", "storefront", "serviceability"],
      { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch },
    );
    expect(okRes.status).toBe(200);
    expect(await okRes.json()).toEqual({
      postalCode: "560001",
      serviceable: true,
      codAvailable: true,
    });

    const invalid422 = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/storefront/serviceability?postalCode=012345",
        {
          method: "GET",
          headers: { host: "kitroom.commerceos.local:3000" },
        },
      ),
      ["v1", "storefront", "serviceability"],
      { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch },
    );
    expect(invalid422.status).toBe(422);

    const conflict409 = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/storefront/serviceability?postalCode=700001",
        {
          method: "GET",
          headers: { host: "kitroom.commerceos.local:3000" },
        },
      ),
      ["v1", "storefront", "serviceability"],
      { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch },
    );
    expect(conflict409.status).toBe(409);

    const callCountBefore = fetchSpy.mock.calls.length;
    const extraParam = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/storefront/serviceability?postalCode=560001&tenantId=evil",
        {
          method: "GET",
          headers: { host: "kitroom.commerceos.local:3000" },
        },
      ),
      ["v1", "storefront", "serviceability"],
      { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch },
    );
    expect(extraParam.status).toBe(403);
    expect(fetchSpy.mock.calls.length).toBe(callCountBefore);
  });

  it("enforces cart BFF allowlist, CSRF, Origin, If-Match, and cookie sanitization (8E.1)", async () => {
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input));
      const h = new Headers(init?.headers);
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");
      expect(h.get("x-internal-tenant-signature")).toBeTruthy();

      if (url.pathname === "/api/v1/cart/items" && init?.method === "POST") {
        expect(h.get("x-csrf-token")).toBe("preauth-csrf-token");
        expect(h.get("origin")).toBe("http://kitroom.commerceos.local:3000");
        const resHeaders = new Headers({
          "content-type": "application/json",
          etag: '"1"',
        });
        resHeaders.append(
          "set-cookie",
          "cos_guest_cart=opaque_guest_123; Domain=.commerceos.local; Path=/; HttpOnly; SameSite=Lax; Max-Age=2592000",
        );
        return new Response(
          JSON.stringify({
            cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            guestCart: true,
            status: "ACTIVE",
            version: 1,
            items: [],
            totalUnits: 1,
          }),
          { status: 200, headers: resHeaders },
        );
      }

      if (
        url.pathname === "/api/v1/cart/items/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb" &&
        init?.method === "PATCH"
      ) {
        expect(h.get("if-match")).toBe('"1"');
        expect(h.get("cookie")).toContain("cos_guest_cart=opaque_guest_123");
        expect(h.get("cookie")).not.toContain("cos_merchant");
        return new Response(
          JSON.stringify({
            cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
            guestCart: true,
            status: "ACTIVE",
            version: 2,
            items: [],
            totalUnits: 2,
          }),
          { status: 200, headers: { "content-type": "application/json", etag: '"2"' } },
        );
      }

      return new Response("{}", { status: 500 });
    });
    const deps = { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch };

    // Missing CSRF rejected without touching upstream
    const noCsrf = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/cart/items", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local:3000",
          origin: "http://kitroom.commerceos.local:3000",
          "content-type": "application/json",
        },
        body: JSON.stringify({ variantId: "11111111-1111-4111-8111-111111111111", quantity: 1 }),
      }),
      ["v1", "cart", "items"],
      deps,
    );
    expect(noCsrf.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Cross-origin cart mutation rejected
    const crossOrigin = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/cart/items", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local:3000",
          origin: "https://evil.example",
          "x-csrf-token": "preauth-csrf-token",
          "content-type": "application/json",
        },
        body: JSON.stringify({ variantId: "11111111-1111-4111-8111-111111111111", quantity: 1 }),
      }),
      ["v1", "cart", "items"],
      deps,
    );
    expect(crossOrigin.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Unsupported method on /api/v1/cart -> 405
    const postRootCart = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/cart", {
        method: "POST",
        headers: { host: "kitroom.commerceos.local:3000" },
      }),
      ["v1", "cart"],
      deps,
    );
    expect(postRootCart.status).toBe(405);

    // Invalid cart item UUID -> 400
    const badUuid = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/cart/items/not-a-uuid", {
        method: "PATCH",
        headers: { host: "kitroom.commerceos.local:3000" },
      }),
      ["v1", "cart", "items", "not-a-uuid"],
      deps,
    );
    expect(badUuid.status).toBe(400);

    // Valid POST /api/v1/cart/items strips upstream Domain= from guest cookie
    const addRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/cart/items", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local:3000",
          origin: "http://kitroom.commerceos.local:3000",
          "x-csrf-token": "preauth-csrf-token",
          "content-type": "application/json",
        },
        body: JSON.stringify({ variantId: "11111111-1111-4111-8111-111111111111", quantity: 1 }),
      }),
      ["v1", "cart", "items"],
      deps,
    );
    expect(addRes.status).toBe(200);
    expect(addRes.headers.get("etag")).toBe('"1"');
    const setCookie = addRes.headers.get("set-cookie") ?? "";
    expect(setCookie).toContain("cos_guest_cart=opaque_guest_123");
    expect(setCookie).toContain("HttpOnly");
    expect(setCookie).toContain("SameSite=Lax");
    expect(setCookie.toLowerCase()).not.toContain("domain=");

    // Missing If-Match on PATCH -> 412 without hitting upstream
    const missingIfMatch = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/cart/items/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        {
          method: "PATCH",
          headers: {
            host: "kitroom.commerceos.local:3000",
            origin: "http://kitroom.commerceos.local:3000",
            "x-csrf-token": "preauth-csrf-token",
            "content-type": "application/json",
          },
          body: JSON.stringify({ quantity: 2 }),
        },
      ),
      ["v1", "cart", "items", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"],
      deps,
    );
    expect(missingIfMatch.status).toBe(412);

    // Valid PATCH forwards approved guest cookie (discarding merchant cookies) and If-Match
    const patchRes = await handleStorefrontBffRequest(
      new Request(
        "http://kitroom.commerceos.local:3000/api/v1/cart/items/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        {
          method: "PATCH",
          headers: {
            host: "kitroom.commerceos.local:3000",
            origin: "http://kitroom.commerceos.local:3000",
            "x-csrf-token": "preauth-csrf-token",
            "if-match": '"1"',
            "content-type": "application/json",
            cookie: "cos_guest_cart=opaque_guest_123; cos_merchant=secret_merchant_cookie",
          },
          body: JSON.stringify({ quantity: 2 }),
        },
      ),
      ["v1", "cart", "items", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"],
      deps,
    );
    expect(patchRes.status).toBe(200);
    expect(patchRes.headers.get("etag")).toBe('"2"');
  });

  it("enforces Origin, CSRF, JSON content-type, and credential forwarding on 8E.3 coupon, quote, and account routes", async () => {
    const fetchSpy = vi.fn(async () => {
      return new Response(JSON.stringify({ quoteId: "q1" }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    });
    const deps = { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch };

    // Missing CSRF on POST /api/v1/checkout/quote -> 403
    const noCsrfQuote = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/checkout/quote", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "content-type": "application/json",
        },
        body: JSON.stringify({ cartVersion: 1, paymentMethod: "PREPAID" }),
      }),
      ["v1", "checkout", "quote"],
      deps,
    );
    expect(noCsrfQuote.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Cross-origin on PUT /api/v1/cart/coupon -> 403
    const crossOriginCoupon = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/cart/coupon", {
        method: "PUT",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "https://evil.example",
          "x-csrf-token": "csrf_ok",
          "content-type": "application/json",
        },
        body: JSON.stringify({ couponCode: "KIT10" }),
      }),
      ["v1", "cart", "coupon"],
      deps,
    );
    expect(crossOriginCoupon.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Valid POST /api/v1/checkout/quote forwards approved cookies, CSRF, Origin, and HMAC
    const okQuote = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/checkout/quote", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "x-csrf-token": "csrf_ok",
          "content-type": "application/json",
          cookie: "cos_guest_cart=guest_tok; other_cookie=ignored",
        },
        body: JSON.stringify({ cartVersion: 1, paymentMethod: "PREPAID" }),
      }),
      ["v1", "checkout", "quote"],
      deps,
    );
    expect(okQuote.status).toBe(200);
    expect(okQuote.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    expect(fetchSpy).toHaveBeenCalledTimes(1);
    const forwardedHeaders = new Headers(
      ((fetchSpy.mock.calls[0] as unknown[] | undefined)?.[1] as RequestInit | undefined)?.headers,
    );
    expect(forwardedHeaders.get("x-csrf-token")).toBe("csrf_ok");
    expect(forwardedHeaders.get("cookie")).toContain("cos_guest_cart=guest_tok");
    expect(forwardedHeaders.get("cookie")).not.toContain("other_cookie");
    expect(forwardedHeaders.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local");
  });

  it("enforces Idempotency-Key, CSRF, strict body allowlist, and guest-order cookies on 8E.4 order routes", async () => {
    const orderId = "11111111-1111-4111-8111-111111111111";
    const quoteId = "22222222-2222-4222-8222-222222222222";
    const fetchSpy = vi.fn(async (input: RequestInfo | URL) => {
      const url = typeof input === "string" ? input : input.toString();
      if (url.endsWith(`/api/v1/checkout/orders/${orderId}/status`)) {
        return new Response(
          JSON.stringify({
            orderId,
            orderNumber: "ORD-2026-00001",
            status: "CONFIRMED",
            paymentMethod: "COD",
            grandTotalPaise: 410800,
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      const headers = new Headers({
        "content-type": "application/json",
        location: `/api/v1/checkout/orders/${orderId}/status`,
      });
      headers.append(
        "set-cookie",
        "cos_guest_order=guest_ord_tok_abc; Path=/; Max-Age=2592000; HttpOnly; SameSite=Lax",
      );
      headers.append("set-cookie", "cos_guest_cart=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax");
      return new Response(
        JSON.stringify({
          orderId,
          orderNumber: "ORD-2026-00001",
          status: "CONFIRMED",
          paymentMethod: "COD",
          grandTotalPaise: 410800,
        }),
        { status: 201, headers },
      );
    });
    const deps = { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch };

    // Missing Idempotency-Key rejected 422 before upstream call
    const missingKey = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/checkout/orders", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "x-csrf-token": "csrf_ok",
          "content-type": "application/json",
        },
        body: JSON.stringify({ quoteId, paymentMethod: "COD" }),
      }),
      ["v1", "checkout", "orders"],
      deps,
    );
    expect(missingKey.status).toBe(422);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Unexpected financial override field rejected 400
    const spoofedPrice = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/checkout/orders", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "x-csrf-token": "csrf_ok",
          "idempotency-key": "cos-order-key-1",
          "content-type": "application/json",
        },
        body: JSON.stringify({ quoteId, paymentMethod: "COD", grandTotalPaise: 100 }),
      }),
      ["v1", "checkout", "orders"],
      deps,
    );
    expect(spoofedPrice.status).toBe(400);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Valid order creation forwards Idempotency-Key, CSRF, approved cookies, and returns sanitized Set-Cookie + 201
    const okOrder = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/checkout/orders", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "x-csrf-token": "csrf_ok",
          "idempotency-key": "cos-order-key-1",
          "content-type": "application/json",
          cookie: "cos_guest_cart=guest_cart_1; bad_cookie=ignore",
        },
        body: JSON.stringify({
          quoteId,
          contactEmail: "buyer@example.com",
          contactPhone: "9876543210",
          paymentMethod: "COD",
        }),
      }),
      ["v1", "checkout", "orders"],
      deps,
    );
    expect(okOrder.status).toBe(201);
    expect(okOrder.headers.get("location")).toBe(`/api/v1/checkout/orders/${orderId}/status`);
    expect(okOrder.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    const setCookies = okOrder.headers.getSetCookie();
    expect(setCookies.some((c) => c.startsWith("cos_guest_order=guest_ord_tok_abc;"))).toBe(true);
    expect(setCookies.some((c) => c.startsWith("cos_guest_cart=;"))).toBe(true);

    // Status GET forwards cos_guest_order cookie only
    const statusRes = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local/api/v1/checkout/orders/${orderId}/status`, {
        method: "GET",
        headers: {
          host: "kitroom.commerceos.local",
          cookie: "cos_guest_order=guest_ord_tok_abc; extra_unrelated=drop",
        },
      }),
      ["v1", "checkout", "orders", orderId, "status"],
      deps,
    );
    expect(statusRes.status).toBe(200);
    const statusForwarded = new Headers(
      ((fetchSpy.mock.calls[1] as unknown[] | undefined)?.[1] as RequestInit | undefined)?.headers,
    );
    expect(statusForwarded.get("cookie")).toBe("cos_guest_order=guest_ord_tok_abc");
  });

  it("enforces 8E.5 payment initiation/verification validation and open-redirect-safe 303 callbacks", async () => {
    const orderId = "11111111-1111-4111-8111-111111111111";
    const attemptId = "44444444-4444-4444-8444-444444444444";
    const sig = "a".repeat(64);
    let callbackRedirectTarget = `http://kitroom.commerceos.local/checkout/confirmation?orderId=${orderId}&attemptId=${attemptId}&paymentStatus=captured`;

    const fetchSpy = vi.fn(async (input: RequestInfo | URL) => {
      const url = typeof input === "string" ? input : input.toString();
      if (url.includes("/payment-attempts")) {
        return new Response(
          JSON.stringify({
            attemptId,
            orderId,
            providerOrderId: "order_rzp_123",
            publicKeyId: "rzp_test_key",
            expectedAmountPaise: 205900,
            currency: "INR",
            state: "PENDING",
          }),
          { status: 201, headers: { "content-type": "application/json" } },
        );
      }
      if (url.endsWith("/api/v1/payments/verify")) {
        return new Response(
          JSON.stringify({
            attemptId,
            orderId,
            state: "CAPTURED",
            signatureVerified: true,
            paymentCaptured: true,
            orderConfirmedByVerification: true,
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      return new Response(null, {
        status: 303,
        headers: {
          location: callbackRedirectTarget,
          "set-cookie": "cos_guest_order=guest_ord_cb; Path=/; HttpOnly; SameSite=Lax",
        },
      });
    });
    const deps = { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch };

    // Missing Idempotency-Key on payment-attempts -> 422
    const noKeyPay = await handleStorefrontBffRequest(
      new Request(
        `http://kitroom.commerceos.local/api/v1/checkout/orders/${orderId}/payment-attempts`,
        {
          method: "POST",
          headers: {
            host: "kitroom.commerceos.local",
            origin: "http://kitroom.commerceos.local",
            "x-csrf-token": "csrf_ok",
            "content-type": "application/json",
          },
          body: JSON.stringify({}),
        },
      ),
      ["v1", "checkout", "orders", orderId, "payment-attempts"],
      deps,
    );
    expect(noKeyPay.status).toBe(422);

    // Valid payment initiation -> 201
    const okPayInit = await handleStorefrontBffRequest(
      new Request(
        `http://kitroom.commerceos.local/api/v1/checkout/orders/${orderId}/payment-attempts`,
        {
          method: "POST",
          headers: {
            host: "kitroom.commerceos.local",
            origin: "http://kitroom.commerceos.local",
            "x-csrf-token": "csrf_ok",
            "idempotency-key": "cos-pay-1",
            "content-type": "application/json",
            cookie: "cos_guest_order=guest_ord_1",
          },
          body: JSON.stringify({ checkoutChannel: "RAZORPAY_HOSTED" }),
        },
      ),
      ["v1", "checkout", "orders", orderId, "payment-attempts"],
      deps,
    );
    expect(okPayInit.status).toBe(201);

    // Invalid verify payload (extra field or short signature) rejected before upstream
    const badVerify = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/payments/verify", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "x-csrf-token": "csrf_ok",
          "content-type": "application/json",
        },
        body: JSON.stringify({
          attemptId,
          razorpayOrderId: "order_rzp_123",
          razorpayPaymentId: "pay_123",
          razorpaySignature: "short",
        }),
      }),
      ["v1", "payments", "verify"],
      deps,
    );
    expect(badVerify.status).toBe(422);

    const okVerify = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local/api/v1/payments/verify", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          origin: "http://kitroom.commerceos.local",
          "x-csrf-token": "csrf_ok",
          "content-type": "application/json",
          cookie: "cos_guest_order=guest_ord_1",
        },
        body: JSON.stringify({
          attemptId,
          razorpayOrderId: "order_rzp_123",
          razorpayPaymentId: "pay_123",
          razorpaySignature: sig,
        }),
      }),
      ["v1", "payments", "verify"],
      deps,
    );
    expect(okVerify.status).toBe(200);

    // External Razorpay form POST callback (NO browser CSRF/Origin) -> 303 See Other to exact verified confirmation route
    const okCallback = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local/api/v1/payments/callback/${attemptId}`, {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          "content-type": "application/x-www-form-urlencoded",
          cookie: "cos_guest_order=guest_ord_1",
        },
        body: new URLSearchParams({
          razorpay_order_id: "order_rzp_123",
          razorpay_payment_id: "pay_123",
          razorpay_signature: sig,
        }).toString(),
      }),
      ["v1", "payments", "callback", attemptId],
      deps,
    );
    expect(okCallback.status).toBe(303);
    expect(okCallback.headers.get("location")).toBe(
      `http://kitroom.commerceos.local/checkout/confirmation?orderId=${orderId}&attemptId=${attemptId}&paymentStatus=captured`,
    );
    expect(okCallback.headers.get("cache-control")).toBe("no-store, private, max-age=0");

    // Open-redirect / rogue Location from upstream blocked with 502 UNSAFE_UPSTREAM_REDIRECT
    callbackRedirectTarget = `https://evil.example/checkout/confirmation?orderId=${orderId}&attemptId=${attemptId}&paymentStatus=captured`;
    const blockedOpenRedirect = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local/api/v1/payments/callback/${attemptId}`, {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local",
          "content-type": "application/x-www-form-urlencoded",
        },
        body: `razorpay_order_id=order_rzp_123`,
      }),
      ["v1", "payments", "callback", attemptId],
      deps,
    );
    expect(blockedOpenRedirect.status).toBe(502);
  });
});
