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

const VALID_ID = "11111111-1111-4111-8111-111111111111";

describe("Phase 8F.3 account BFF allowlist, If-Match, strict field validation & ETag forwarding", () => {
  it("allowlists profile and address routes while keeping deferred account routes blocked", () => {
    for (const [method, segs] of [
      ["GET", ["v1", "account", "profile"]],
      ["PATCH", ["v1", "account", "profile"]],
      ["GET", ["v1", "account", "addresses"]],
      ["POST", ["v1", "account", "addresses"]],
      ["GET", ["v1", "account", "addresses", VALID_ID]],
      ["PATCH", ["v1", "account", "addresses", VALID_ID]],
      ["DELETE", ["v1", "account", "addresses", VALID_ID]],
    ] as const) {
      const ok = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(ok.ok).toBe(true);
    }

    const badId = validatePublicBffRoute(
      "GET",
      ["v1", "account", "addresses", "not-a-uuid"],
      new URLSearchParams(),
      TEST_ENV.backendOrigin,
    );
    expect(badId.ok).toBe(false);
    if (!badId.ok) expect(badId.status).toBe(400);

    for (const [method, segs] of [
      ["DELETE", ["v1", "account", "profile"]],
      ["PUT", ["v1", "account", "profile"]],
      ["PUT", ["v1", "account", "addresses", VALID_ID]],
      ["POST", ["v1", "account", "addresses", VALID_ID]],
    ] as const) {
      const wrongMethod = validatePublicBffRoute(
        method,
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(wrongMethod.ok).toBe(false);
      if (!wrongMethod.ok) expect(wrongMethod.status).toBe(405);
    }

    for (const segs of [
      ["v1", "account", "orders"],
      ["v1", "account", "orders", VALID_ID],
      ["v1", "account", "returns"],
      ["v1", "account", "privacy-requests"],
      ["v1", "account", "privacy-requests", VALID_ID, "export"],
    ]) {
      const blocked = validatePublicBffRoute(
        "GET",
        segs,
        new URLSearchParams(),
        TEST_ENV.backendOrigin,
      );
      expect(blocked.ok).toBe(false);
      if (!blocked.ok) expect(blocked.status).toBe(403);
    }
  });

  it("enforces If-Match, strict JSON field allowlists, CSRF, Origin, and forwards ETag on PATCH /profile", async () => {
    const fetchMock = vi.fn(async () => {
      return new Response(
        JSON.stringify({
          id: VALID_ID,
          normalizedEmail: "meera@example.com",
          displayName: "Meera Updated",
          phone: "9876543210",
          marketingConsent: true,
          emailVerified: true,
          version: 3,
        }),
        {
          status: 200,
          headers: { "Content-Type": "application/json", ETag: '"3"' },
        },
      );
    });

    const missingIfMatch = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/account/profile", {
        method: "PATCH",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          Cookie: "cos_shopper=sess-1",
        },
        body: JSON.stringify({ displayName: "Meera Updated" }),
      }),
      ["v1", "account", "profile"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(missingIfMatch.status).toBe(412);

    const extraField = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/account/profile", {
        method: "PATCH",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          "If-Match": '"2"',
          Cookie: "cos_shopper=sess-1",
        },
        body: JSON.stringify({ displayName: "Meera", normalizedEmail: "hacked@example.com" }),
      }),
      ["v1", "account", "profile"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(extraField.status).toBe(400);

    const okRes = await handleStorefrontBffRequest(
      new Request("http://kitroom.commerceos.local:3000/api/v1/account/profile", {
        method: "PATCH",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "Content-Type": "application/json",
          "X-CSRF-Token": "tok-1",
          "If-Match": '"2"',
          Cookie: "cos_shopper=sess-1",
        },
        body: JSON.stringify({ displayName: "Meera Updated", marketingConsent: true }),
      }),
      ["v1", "account", "profile"],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(okRes.status).toBe(200);
    expect(okRes.headers.get("etag")).toBe('"3"');
    expect(okRes.headers.get("cache-control")).toBe("no-store, private, max-age=0");
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it("supports bodyless DELETE /addresses/{id} returning 204 and rejects missing CSRF or tenant overrides", async () => {
    const fetchMock = vi.fn(async () => new Response(null, { status: 204 }));

    const noCsrf = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local:3000/api/v1/account/addresses/${VALID_ID}`, {
        method: "DELETE",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          Cookie: "cos_shopper=sess-1",
        },
      }),
      ["v1", "account", "addresses", VALID_ID],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(noCsrf.status).toBe(403);

    const tenantOverride = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local:3000/api/v1/account/addresses/${VALID_ID}`, {
        method: "DELETE",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "X-CSRF-Token": "tok-1",
          "X-Tenant-Id": VALID_ID,
          Cookie: "cos_shopper=sess-1",
        },
      }),
      ["v1", "account", "addresses", VALID_ID],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(tenantOverride.status).toBe(403);

    const okDelete = await handleStorefrontBffRequest(
      new Request(`http://kitroom.commerceos.local:3000/api/v1/account/addresses/${VALID_ID}`, {
        method: "DELETE",
        headers: {
          Host: "kitroom.commerceos.local:3000",
          Origin: "http://kitroom.commerceos.local:3000",
          "X-CSRF-Token": "tok-1",
          Cookie: "cos_shopper=sess-1",
        },
      }),
      ["v1", "account", "addresses", VALID_ID],
      { env: TEST_ENV, fetchImpl: fetchMock },
    );
    expect(okDelete.status).toBe(204);
    expect(okDelete.headers.get("cache-control")).toBe("no-store, private, max-age=0");
  });
});
