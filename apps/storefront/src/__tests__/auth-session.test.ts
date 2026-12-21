// @vitest-environment node

import { describe, expect, it, vi } from "vitest";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import {
  buildApprovedShopperCookieHeader,
  buildClearShopperSessionSetCookies,
  extractSanitizedSetCookies,
  sanitizeUpstreamSetCookie,
} from "../lib/security/cookies";
import {
  buildExpectedStorefrontOrigin,
  validateStorefrontMutationOrigin,
} from "../lib/security/csrf";
import { handleStorefrontBffRequest } from "../lib/tenant/bff-proxy";
import { resolveSsrShopperSession } from "../lib/tenant/session-resolver";

const TEST_SECRET = Buffer.alloc(32, 0x6b).toString("base64");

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

describe("Shopper cookies and Set-Cookie sanitization (8A.4)", () => {
  it("forwards only approved shopper cookies and strips merchant/platform/unrelated cookies", () => {
    const raw =
      "cos_merchant=secret-merchant; __Host-cos_shopper=shopper-tok-1; cos_shopper_csrf=csrf-bind-1; ga=123; cos_platform=plat-tok";
    expect(buildApprovedShopperCookieHeader(raw)).toBe(
      "__Host-cos_shopper=shopper-tok-1; cos_shopper_csrf=csrf-bind-1",
    );
    expect(buildApprovedShopperCookieHeader("cos_merchant=only-merchant; theme=dark")).toBeNull();
  });

  it("sanitizes multiple Set-Cookie headers, forces Path=/, strips Domain=, and preserves HttpOnly/SameSite/Secure", () => {
    const headers = new Headers();
    headers.append(
      "Set-Cookie",
      "__Host-cos_shopper=tok123; Path=/api; Domain=commerceos.in; Max-Age=3600; HttpOnly; SameSite=Lax",
    );
    headers.append(
      "Set-Cookie",
      "cos_shopper_csrf=bind456; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
    );
    headers.append("Set-Cookie", "__Host-cos_merchant=should-never-pass; Path=/; HttpOnly; Secure");

    const sanitized = extractSanitizedSetCookies(headers, { forceSecure: false });
    expect(sanitized).toHaveLength(2);
    expect(sanitized[0]).toBe(
      "__Host-cos_shopper=tok123; Path=/; Max-Age=3600; HttpOnly; Secure; SameSite=Lax",
    );
    expect(sanitized[0]).not.toContain("Domain=");
    expect(sanitized[1]).toBe(
      "cos_shopper_csrf=bind456; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
    );
  });

  it("rejects non-shopper cookies and generates clean logout clear cookies", () => {
    expect(sanitizeUpstreamSetCookie("arbitrary=val; Path=/")).toBeNull();
    const cleared = buildClearShopperSessionSetCookies(true);
    expect(cleared).toEqual([
      "__Host-cos_shopper=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
      "__Host-cos_shopper_csrf=; Path=/; Max-Age=0; HttpOnly; Secure; SameSite=Lax",
    ]);
  });
});

describe("SSR shopper session resolution (8A.4)", () => {
  it("returns ANONYMOUS immediately without calling backend when no shopper session cookie is present", async () => {
    const fetchSpy = vi.fn();
    const session = await resolveSsrShopperSession({
      headers: new Headers({ host: "kitroom.commerceos.local", cookie: "cos_merchant=ignored" }),
      resolvedHost: "kitroom.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: fetchSpy as unknown as typeof fetch,
    });
    expect(session).toEqual({ status: "ANONYMOUS" });
    expect(fetchSpy).not.toHaveBeenCalled();
  });

  it("resolves AUTHENTICATED shopper identity from valid cookie without leaking tokens or userId", async () => {
    const fakeFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(String(input)).toBe("http://127.0.0.1:8080/api/v1/auth/session");
      expect(init?.cache).toBe("no-store");
      const h = new Headers(init?.headers);
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");
      expect(h.get("cookie")).toBe("cos_shopper=valid-shopper-tok");

      return new Response(
        JSON.stringify({
          authenticated: true,
          audience: "SHOPPER",
          userId: "00000000-0000-0000-0000-000000000123",
          displayName: "Alex Sharma",
          emailMasked: "a***@example.com",
          emailVerified: true,
          authState: "AUTHENTICATED",
          csrfToken: "secret-csrf-should-not-enter-ssr-props",
        }),
        { status: 200, headers: { "content-type": "application/json" } },
      );
    });

    const session = await resolveSsrShopperSession({
      headers: new Headers({
        host: "kitroom.commerceos.local:3000",
        cookie: "cos_shopper=valid-shopper-tok",
      }),
      resolvedHost: "kitroom.commerceos.local",
      resolvedPort: 3000,
      env: makeTestEnv(),
      fetchImpl: fakeFetch as unknown as typeof fetch,
    });

    expect(session).toEqual({
      status: "AUTHENTICATED",
      shopper: {
        displayName: "Alex Sharma",
        emailMasked: "a***@example.com",
        emailVerified: true,
      },
    });
    expect(JSON.stringify(session)).not.toContain("secret-csrf");
    expect(JSON.stringify(session)).not.toContain("00000000-0000-0000-0000-000000000123");
  });

  it("maps expired/revoked/cross-tenant session to SESSION_EXPIRED and backend outage to AUTH_UNAVAILABLE", async () => {
    const expiredFetch = vi.fn(async () => {
      return new Response(JSON.stringify({ authenticated: false, audience: "SHOPPER" }), {
        status: 200,
        headers: { "content-type": "application/json" },
      });
    });
    const expired = await resolveSsrShopperSession({
      headers: new Headers({
        host: "loomcraft.commerceos.local",
        cookie: "cos_shopper=kitroom-session-replayed",
      }),
      resolvedHost: "loomcraft.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: expiredFetch as unknown as typeof fetch,
    });
    expect(expired).toEqual({ status: "SESSION_EXPIRED" });

    const outageFetch = vi.fn(async () => {
      throw new Error("ECONNREFUSED");
    });
    const unavailable = await resolveSsrShopperSession({
      headers: new Headers({
        host: "kitroom.commerceos.local",
        cookie: "cos_shopper=valid-tok",
      }),
      resolvedHost: "kitroom.commerceos.local",
      env: makeTestEnv(),
      fetchImpl: outageFetch as unknown as typeof fetch,
    });
    expect(unavailable).toEqual({ status: "AUTH_UNAVAILABLE" });
  });
});

describe("Approved auth BFF routes, CSRF, and Origin enforcement (8A.4)", () => {
  it("validates Origin and Referer strictly on mutations", () => {
    const expected = buildExpectedStorefrontOrigin("http", "kitroom.commerceos.local", 3000);
    expect(expected).toBe("http://kitroom.commerceos.local:3000");

    expect(
      validateStorefrontMutationOrigin(
        new Headers({ origin: "http://kitroom.commerceos.local:3000" }),
        expected,
      ).ok,
    ).toBe(true);

    expect(
      validateStorefrontMutationOrigin(
        new Headers({ origin: "http://loomcraft.commerceos.local:3000" }),
        expected,
      ).ok,
    ).toBe(false);

    expect(validateStorefrontMutationOrigin(new Headers({ origin: "null" }), expected).ok).toBe(
      false,
    );
  });

  it("blocks missing CSRF, untrusted Origin, and unapproved auth endpoints while forwarding approved login/logout", async () => {
    const fetchSpy = vi.fn();
    const deps = { env: makeTestEnv(), fetchImpl: fetchSpy as unknown as typeof fetch };

    // Unapproved auth, deferred order payment, and account endpoints remain blocked
    for (const segments of [
      ["v1", "auth", "register"],
      ["v1", "auth", "mfa", "enroll"],
      ["v1", "auth", "workspaces"],
      ["v1", "account", "orders"],
      ["v1", "checkout", "orders", "00000000-0000-4000-8000-000000000001", "payment-attempts"],
      ["v1", "payments", "verify"],
    ]) {
      const blocked = await handleStorefrontBffRequest(
        new Request(`http://kitroom.commerceos.local/api/${segments.join("/")}`, {
          method: "POST",
          headers: {
            host: "kitroom.commerceos.local",
            origin: "http://kitroom.commerceos.local",
            "x-csrf-token": "tok",
          },
        }),
        segments,
        deps,
      );
      expect(blocked.status).toBe(403);
    }

    // Wrong Origin rejected
    const badOrigin = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/login", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local:3000",
          origin: "https://evil.example",
          "x-csrf-token": "tok",
          "content-type": "application/json",
        },
        body: JSON.stringify({ email: "a@b.com", password: "pw" }),
      }),
      ["v1", "auth", "login"],
      deps,
    );
    expect(badOrigin.status).toBe(403);

    // Missing CSRF token rejected
    const missingCsrf = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/login", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local:3000",
          origin: "http://kitroom.commerceos.local:3000",
          "content-type": "application/json",
        },
        body: JSON.stringify({ email: "a@b.com", password: "pw" }),
      }),
      ["v1", "auth", "login"],
      deps,
    );
    expect(missingCsrf.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Valid login forwards HMAC host, Origin, X-CSRF-Token, approved cookies, and propagates Path=/ Set-Cookie
    const loginFetch = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      expect(String(input)).toBe("http://127.0.0.1:8080/api/v1/auth/login");
      const h = new Headers(init?.headers);
      expect(h.get("origin")).toBe("http://kitroom.commerceos.local:3000");
      expect(h.get("x-csrf-token")).toBe("preauth-csrf-1");
      expect(h.get("cookie")).toBe("cos_shopper_csrf=preauth-bind-1");
      expect(h.get("x-internal-tenant-host")).toBe("kitroom.commerceos.local:3000");

      const resHeaders = new Headers({ "content-type": "application/json" });
      resHeaders.append(
        "Set-Cookie",
        "cos_shopper=new-session-tok; Path=/; HttpOnly; SameSite=Lax; Domain=bad.example",
      );
      resHeaders.append(
        "Set-Cookie",
        "cos_shopper_csrf=; Path=/; Max-Age=0; HttpOnly; SameSite=Lax",
      );
      return new Response(
        JSON.stringify({ authenticated: true, audience: "SHOPPER", displayName: "Shopper" }),
        { status: 200, headers: resHeaders },
      );
    });

    const loginRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/login", {
        method: "POST",
        headers: {
          host: "kitroom.commerceos.local:3000",
          origin: "http://kitroom.commerceos.local:3000",
          "x-csrf-token": "preauth-csrf-1",
          cookie: "cos_shopper_csrf=preauth-bind-1; cos_merchant=strip-me",
          "content-type": "application/json",
        },
        body: JSON.stringify({ email: "shopper@kitroom.example", password: "Password!123" }),
      }),
      ["v1", "auth", "login"],
      { env: makeTestEnv(), fetchImpl: loginFetch as unknown as typeof fetch },
    );

    expect(loginRes.status).toBe(200);
    expect(loginRes.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    const setCookies = loginRes.headers.getSetCookie();
    expect(setCookies).toHaveLength(2);
    expect(setCookies[0]).toContain("cos_shopper=new-session-tok; Path=/; HttpOnly; SameSite=Lax");
    expect(setCookies[0]).not.toContain("Domain=");
  });
});
