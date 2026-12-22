// @vitest-environment node
import { describe, expect, it, vi } from "vitest";
import { applyStorefrontPageSecurityHeaders } from "../lib/security/csp";
import { handleStorefrontBffRequest } from "../lib/tenant/bff-proxy";
import { validatePublicBffRoute } from "../lib/tenant/proxy-policy";

const TEST_ENV = {
  nodeEnv: "test" as const,
  backendOrigin: "http://127.0.0.1:8080",
  internalHmacSecret: Buffer.from("0123456789abcdef0123456789abcdef").toString("base64"),
  trustForwardedHost: false,
  trustedProxyHosts: [] as const,
  baseDomain: "commerceos.local",
  requestTimeoutMs: 5000,
};

describe("Phase 8F.1 auth BFF allowlist, strict field checks & referrer policy", () => {
  it("allowlists only the 5 new shopper auth POST endpoints and keeps MFA, merge, and 8F.3 account routes blocked", () => {
    for (const segs of [
      ["v1", "auth", "register"],
      ["v1", "auth", "verify-email"],
      ["v1", "auth", "verify-email", "resend"],
      ["v1", "auth", "password", "reset-request"],
      ["v1", "auth", "password", "reset"],
    ]) {
      const ok = validatePublicBffRoute(
        "POST",
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(ok.ok).toBe(true);
      const getDenied = validatePublicBffRoute(
        "GET",
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(getDenied.ok).toBe(false);
      if (!getDenied.ok) expect(getDenied.status).toBe(405);
    }

    for (const [method, segs] of [
      ["POST", ["v1", "auth", "mfa", "enroll"]],
      ["GET", ["v1", "cart", "merge"]],
      ["DELETE", ["v1", "account", "profile"]],
      ["POST", ["v1", "account", "addresses", "11111111-1111-4111-8111-111111111111"]],
      ["GET", ["v1", "account", "returns", "orders", "11111111-1111-4111-8111-111111111111"]],
      [
        "POST",
        [
          "v1",
          "account",
          "orders",
          "11111111-1111-4111-8111-111111111111",
          "cancellation-requests",
        ],
      ],
    ] as const) {
      const res = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(res.ok).toBe(false);
      if (!res.ok) expect([403, 405]).toContain(res.status);
    }
  });

  it("preserves HTTP 202 on registration and rejects unexpected JSON fields, missing CSRF, and untrusted Origin", async () => {
    const fetchMock = vi.fn(async () => {
      return new Response(JSON.stringify({ accepted: true, message: "Check your email." }), {
        status: 202,
        headers: { "Content-Type": "application/json" },
      });
    });

    const okRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/register", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          Cookie: "cos_shopper_csrf=pre1",
        },
        body: JSON.stringify({
          email: "shopper@example.com",
          password: "StrongPassword!123",
          displayName: "Meera Nair",
        }),
      }),
      ["v1", "auth", "register"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(okRes.status).toBe(202);
    expect(okRes.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    expect(fetchMock).toHaveBeenCalledTimes(1);

    const extraFieldRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/register", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
        },
        body: JSON.stringify({
          email: "shopper@example.com",
          password: "StrongPassword!123",
          displayName: "Meera Nair",
          role: "OWNER",
        }),
      }),
      ["v1", "auth", "register"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(extraFieldRes.status).toBe(400);

    const noCsrfRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/password/reset-request", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ email: "shopper@example.com" }),
      }),
      ["v1", "auth", "password", "reset-request"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(noCsrfRes.status).toBe(403);

    const badOriginRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/auth/password/reset", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "https://evil.example",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
        },
        body: JSON.stringify({ token: "a".repeat(32), newPassword: "StrongPassword!123" }),
      }),
      ["v1", "auth", "password", "reset"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(badOriginRes.status).toBe(403);
  });

  it("supports Referrer-Policy: no-referrer without Razorpay origins for sensitive auth token pages", () => {
    const headers = new Headers();
    const csp = applyStorefrontPageSecurityHeaders(headers, {
      nonce: "1234567890abcdef123456",
      isDev: false,
      isHttps: true,
      allowRazorpayCheckout: false,
      isNoIndex: true,
      referrerPolicy: "no-referrer",
    });
    expect(headers.get("referrer-policy")).toBe("no-referrer");
    expect(headers.get("x-robots-tag")).toBe("noindex, nofollow");
    expect(csp).not.toContain("razorpay.com");
    expect(csp).not.toContain("unsafe-eval");
  });
});
