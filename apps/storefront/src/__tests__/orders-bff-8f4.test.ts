// @vitest-environment node
import { describe, expect, it, vi } from "vitest";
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

const ORDER_ID = "11111111-1111-4111-8111-111111111111";

describe("Phase 8F.4 orders, invoices & guest tracking BFF policy", () => {
  it("allowlists exact 8F.4 read and tracking challenge routes while blocking 8F.5 mutations", () => {
    for (const [method, segs] of [
      ["GET", ["v1", "account", "orders"]],
      ["GET", ["v1", "account", "orders", ORDER_ID]],
      ["GET", ["v1", "account", "orders", ORDER_ID, "shipments"]],
      ["GET", ["v1", "account", "orders", ORDER_ID, "payments"]],
      ["GET", ["v1", "account", "orders", ORDER_ID, "invoice"]],
      ["GET", ["v1", "account", "orders", ORDER_ID, "invoices"]],
      ["GET", ["v1", "account", "orders", ORDER_ID, "credit-notes"]],
      ["POST", ["v1", "track", "challenges"]],
      ["POST", ["v1", "track", "verify"]],
      ["GET", ["v1", "track", "orders", ORDER_ID]],
      ["GET", ["v1", "track", "orders", ORDER_ID, "shipments"]],
      ["GET", ["v1", "track", "orders", ORDER_ID, "payments"]],
    ] as const) {
      const ok = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(ok.ok, `${method} /${segs.join("/")}`).toBe(true);
    }

    // Wrong methods -> 405
    for (const [method, segs] of [
      ["POST", ["v1", "account", "orders"]],
      ["DELETE", ["v1", "account", "orders", ORDER_ID]],
      ["GET", ["v1", "track", "challenges"]],
      ["GET", ["v1", "track", "verify"]],
      ["POST", ["v1", "track", "orders", ORDER_ID]],
    ] as const) {
      const res = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(res.ok).toBe(false);
      if (!res.ok) expect(res.status).toBe(405);
    }

    // Invalid UUIDs -> 400
    for (const segs of [
      ["v1", "account", "orders", "not-a-uuid"],
      ["v1", "track", "orders", "not-a-uuid", "shipments"],
    ]) {
      const res = validatePublicBffRoute(
        "GET",
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(res.ok).toBe(false);
      if (!res.ok) expect(res.status).toBe(400);
    }

    // Phase 8F.5 routes and guest GST invoices remain blocked (403)
    for (const [method, segs] of [
      ["POST", ["v1", "account", "orders", ORDER_ID, "cancellation-requests"]],
      ["GET", ["v1", "account", "orders", ORDER_ID, "cancellation-requests"]],
      ["GET", ["v1", "account", "returns", "orders", ORDER_ID]],
      ["GET", ["v1", "account", "privacy-requests"]],
      ["GET", ["v1", "track", "orders", ORDER_ID, "invoices"]],
      ["GET", ["v1", "track", "orders", ORDER_ID, "invoice"]],
      ["GET", ["v1", "track", "orders", ORDER_ID, "credit-notes"]],
    ] as const) {
      const res = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(res.ok, `Expected blocked: ${method} /${segs.join("/")}`).toBe(false);
      if (!res.ok) expect(res.status).toBe(403);
    }
  });

  it("validates query params on invoice endpoint and blocks tenant override", () => {
    const validInvoice = validatePublicBffRoute(
      "GET",
      ["v1", "account", "orders", ORDER_ID, "invoice"],
      new URLSearchParams({ shipmentId: ORDER_ID }),
      TEST_ENV.backendOrigin,
    );
    expect(validInvoice.ok).toBe(true);

    const badQuery = validatePublicBffRoute(
      "GET",
      ["v1", "account", "orders", ORDER_ID, "invoice"],
      new URLSearchParams({ tenantId: ORDER_ID }),
      TEST_ENV.backendOrigin,
    );
    expect(badQuery.ok).toBe(false);
    if (!badQuery.ok) expect(badQuery.status).toBe(403);
  });

  it("enforces Origin, CSRF, strict body allowlists, and preserves HttpOnly guest cookie on /track/verify", async () => {
    const fetchSpy = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = new URL(String(input));
      if (url.pathname === "/api/v1/track/challenges") {
        return new Response(
          JSON.stringify({
            accepted: true,
            message: "Check your email.",
            resendCooldownSeconds: 60,
          }),
          { status: 202, headers: { "Content-Type": "application/json" } },
        );
      }
      if (url.pathname === "/api/v1/track/verify") {
        const headers = new Headers({ "Content-Type": "application/json" });
        headers.append(
          "set-cookie",
          "cos_guest_order=abc123; Domain=.commerceos.local; Path=/; HttpOnly; SameSite=Lax; Max-Age=1800",
        );
        return new Response(
          JSON.stringify({ orderId: ORDER_ID, orderNumber: "KR-2026-00001", status: "CONFIRMED" }),
          { status: 200, headers },
        );
      }
      const h = new Headers(init?.headers);
      expect(h.get("cookie")).toContain("cos_guest_order=abc123");
      expect(h.get("cookie")).not.toContain("cos_merchant");
      return new Response(JSON.stringify([]), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    });
    const deps = { env: TEST_ENV, fetchImpl: fetchSpy as unknown as typeof fetch };

    // Missing CSRF -> 403
    const noCsrf = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/track/challenges", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
        },
        body: JSON.stringify({ orderNumber: "KR-2026-00001", email: "guest@example.com" }),
      }),
      ["v1", "track", "challenges"],
      deps,
    );
    expect(noCsrf.status).toBe(403);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Extra field rejected -> 400
    const extraField = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/track/challenges", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
        },
        body: JSON.stringify({
          orderNumber: "KR-2026-00001",
          email: "guest@example.com",
          tenantId: ORDER_ID,
        }),
      }),
      ["v1", "track", "challenges"],
      deps,
    );
    expect(extraField.status).toBe(400);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Valid challenge -> 202 no-store
    const chRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/track/challenges", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          Cookie: "cos_shopper_csrf=pre1",
        },
        body: JSON.stringify({ orderNumber: "KR-2026-00001", email: "guest@example.com" }),
      }),
      ["v1", "track", "challenges"],
      deps,
    );
    expect(chRes.status).toBe(202);
    expect(chRes.headers.get("cache-control")).toBe("no-store, private, max-age=0");

    // Valid verify strips upstream Domain= while preserving HttpOnly + SameSite=Lax
    const vRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/track/verify", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          Cookie: "cos_shopper_csrf=pre1",
        },
        body: JSON.stringify({
          orderNumber: "KR-2026-00001",
          email: "guest@example.com",
          code: "123456",
        }),
      }),
      ["v1", "track", "verify"],
      deps,
    );
    expect(vRes.status).toBe(200);
    const setCookie = vRes.headers.get("set-cookie") ?? "";
    expect(setCookie).toContain("cos_guest_order=abc123");
    expect(setCookie).toContain("HttpOnly");
    expect(setCookie.toLowerCase()).not.toContain("domain=");

    // Subsequent GET /track/orders/{id}/shipments forwards approved guest cookie only
    const shipRes = await handleStorefrontBffRequest(
      new Request(
        `http://kitroom.commerceos.local:3000/api/v1/track/orders/${ORDER_ID}/shipments`,
        {
          method: "GET",
          headers: {
            Host: "kitroom.commerceos.local:3000",
            Cookie: "cos_guest_order=abc123; cos_merchant=secret",
          },
        },
      ),
      ["v1", "track", "orders", ORDER_ID, "shipments"],
      deps,
    );
    expect(shipRes.status).toBe(200);
  });
});
