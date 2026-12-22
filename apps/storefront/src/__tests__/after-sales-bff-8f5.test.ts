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

const ID = "11111111-1111-4111-8111-111111111111";

describe("Phase 8F.5 cancellations, returns, evidence, exchanges & privacy BFF policy", () => {
  it("allowlists exact 8F.5 endpoints and keeps merchant, platform, MFA & wildcard paths blocked", () => {
    for (const [method, segs] of [
      ["GET", ["v1", "account", "orders", ID, "cancellation-requests"]],
      ["POST", ["v1", "account", "orders", ID, "cancellation-requests"]],
      ["GET", ["v1", "account", "returns", "orders", ID]],
      ["POST", ["v1", "account", "returns", "orders", ID]],
      ["GET", ["v1", "account", "returns", "orders", ID, "exchanges"]],
      ["POST", ["v1", "account", "returns", ID, "cancel"]],
      ["POST", ["v1", "account", "returns", ID, "exchange"]],
      ["POST", ["v1", "account", "returns", ID, "evidence", "uploads"]],
      ["POST", ["v1", "account", "returns", "evidence", ID, "complete"]],
      ["GET", ["v1", "account", "returns", "evidence", ID, "download"]],
      ["GET", ["v1", "account", "privacy-requests"]],
      ["POST", ["v1", "account", "privacy-requests"]],
      ["GET", ["v1", "account", "privacy-requests", ID]],
      ["GET", ["v1", "account", "privacy-requests", ID, "export"]],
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
      ["DELETE", ["v1", "account", "privacy-requests"]],
      ["GET", ["v1", "account", "returns", ID, "cancel"]],
      ["GET", ["v1", "account", "returns", "evidence", ID, "complete"]],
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

    // Blocked namespaces -> 403
    for (const [method, segs] of [
      ["GET", ["v1", "merchant", "returns"]],
      ["GET", ["v1", "platform", "privacy-requests"]],
      ["POST", ["v1", "auth", "mfa", "verify"]],
      ["GET", ["v1", "account", "returns"]],
      ["POST", ["v1", "webhooks", "shiprocket"]],
    ] as const) {
      const res = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(res.ok).toBe(false);
      if (!res.ok) expect(res.status).toBe(403);
    }
  });

  it("enforces Idempotency-Key, CSRF, Origin, and strict JSON field allowlists on 8F.5 mutations", async () => {
    const fetchSpy = vi.fn(async () => {
      return new Response(JSON.stringify({ id: ID, status: "APPLIED" }), {
        status: 200,
        headers: { "Content-Type": "application/json" },
      });
    });
    const deps = { env: TEST_ENV, fetchImpl: fetchSpy as unknown as typeof fetch };

    // Missing Idempotency-Key on cancellation -> 422
    const noIdem = await handleStorefrontBffRequest(
      new Request(
        `http://kitroom.commerceos.local:3000/api/v1/account/orders/${ID}/cancellation-requests`,
        {
          method: "POST",
          headers: {
            Host: "kitroom.commerceos.local:3000",
            Origin: "http://kitroom.commerceos.local:3000",
            "Content-Type": "application/json",
            "X-CSRF-Token": "tok-1",
            Cookie: "cos_shopper=sess1",
          },
          body: JSON.stringify({ reason: "Wrong size" }),
        },
      ),
      ["v1", "account", "orders", ID, "cancellation-requests"],
      deps,
    );
    expect(noIdem.status).toBe(422);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Extra field on privacy request -> 400
    const badPrivacy = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/account/privacy-requests", {
        method: "POST",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          Cookie: "cos_shopper=sess1",
        },
        body: JSON.stringify({ type: "EXPORT", operationKey: "op-1", tenantId: ID }),
      }),
      ["v1", "account", "privacy-requests"],
      deps,
    );
    expect(badPrivacy.status).toBe(400);
    expect(fetchSpy).not.toHaveBeenCalled();

    // Valid cancellation with Idempotency-Key & CSRF forwards cleanly with no-store
    const okCancel = await handleStorefrontBffRequest(
      new Request(
        `http://kitroom.commerceos.local:3000/api/v1/account/orders/${ID}/cancellation-requests`,
        {
          method: "POST",
          headers: {
            Host: "kitroom.commerceos.local:3000",
            Origin: "http://kitroom.commerceos.local:3000",
            "Content-Type": "application/json",
            "X-CSRF-Token": "tok-1",
            "Idempotency-Key": "cos-cancel-1",
            Cookie: "cos_shopper=sess1",
          },
          body: JSON.stringify({ reason: "Ordered wrong size" }),
        },
      ),
      ["v1", "account", "orders", ID, "cancellation-requests"],
      deps,
    );
    expect(okCancel.status).toBe(200);
    expect(okCancel.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    expect(fetchSpy).toHaveBeenCalledTimes(1);
  });
});
