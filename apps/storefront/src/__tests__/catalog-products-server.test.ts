// @vitest-environment node
import crypto from "node:crypto";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import { fetchCatalogProducts, toBackendProductsQuery } from "../lib/storefront/catalog-products";
import { EMPTY_CATALOG_STATE } from "../lib/storefront/catalog-state";
import { parseCatalogSearchParams } from "../lib/storefront/catalog-url";
import {
  KITROOM_PRODUCTS_PAGE_FIXTURE,
  LOOMCRAFT_PRODUCTS_PAGE_FIXTURE,
} from "./fixtures/storefront-fixtures";

const TEST_ENV: ServerStorefrontEnv = {
  nodeEnv: "test",
  backendOrigin: "http://127.0.0.1:8080",
  internalHmacSecret: crypto.randomBytes(32).toString("base64"),
  trustForwardedHost: false,
  trustedProxyHosts: [],
  baseDomain: "commerceos.local",
  requestTimeoutMs: 5000,
};

const capturedRequests: Array<{
  url: string;
  signedHost: string | null;
  signature: string | null;
}> = [];

const mswServer = setupServer(
  http.get("http://127.0.0.1:8080/api/v1/storefront/products", ({ request }) => {
    const reqUrl = new URL(request.url);
    const signedHost = request.headers.get("x-internal-tenant-host");
    capturedRequests.push({
      url: `${reqUrl.pathname}${reqUrl.search}`,
      signedHost,
      signature: request.headers.get("x-internal-tenant-signature"),
    });

    if (signedHost === "unknown.commerceos.local") {
      return HttpResponse.json(
        { code: "TENANCY_NOT_RESOLVED", title: "Forbidden", detail: "Unknown host" },
        { status: 403 },
      );
    }

    const cursor = reqUrl.searchParams.get("cursor");
    if (cursor === "tampered-cursor") {
      return HttpResponse.json(
        {
          code: "INVALID_REQUEST",
          title: "Bad Request",
          detail: "Invalid pagination cursor.",
          violations: [{ pointer: "/cursor", message: "Cursor signature mismatch" }],
        },
        { status: 400 },
      );
    }

    if (reqUrl.searchParams.get("attr")?.includes("unknown:x")) {
      return HttpResponse.json(
        {
          code: "VALIDATION_FAILED",
          title: "Unprocessable Entity",
          detail: "Attribute 'unknown' is not enabled for public filtering.",
          violations: [{ pointer: "/attr", message: "Unsupported attribute" }],
        },
        { status: 422 },
      );
    }

    if (reqUrl.searchParams.get("category") === "rate-limit-probe") {
      return HttpResponse.json(
        { code: "RATE_LIMIT_EXCEEDED", title: "Too Many Requests", detail: "Slow down" },
        { status: 429, headers: { "Retry-After": "12" } },
      );
    }

    if (reqUrl.searchParams.get("category") === "outage-probe") {
      return HttpResponse.json(
        { code: "INTERNAL_ERROR", title: "Service Unavailable", detail: "Downstream error" },
        { status: 503 },
      );
    }

    if (reqUrl.searchParams.get("category") === "empty-probe") {
      return HttpResponse.json({ items: [], nextCursor: null, hasMore: false }, { status: 200 });
    }

    if (signedHost === "loomcraft.commerceos.local") {
      return HttpResponse.json(LOOMCRAFT_PRODUCTS_PAGE_FIXTURE, { status: 200 });
    }

    return HttpResponse.json(KITROOM_PRODUCTS_PAGE_FIXTURE, { status: 200 });
  }),
);

beforeAll(() => mswServer.listen({ onUnhandledFrame: "error" }));
afterEach(() => {
  mswServer.resetHandlers();
  capturedRequests.length = 0;
});
afterAll(() => mswServer.close());

describe("Phase 8C.1 catalog server adapter & signed multi-tenant isolation", () => {
  it("translates normalized discovery state into canonical backend query params without raw URL forwarding", async () => {
    const parsed = parseCatalogSearchParams(
      "?category=outerwear&attr=fit:regular&minPrice=100000&maxPrice=350000&sort=PRICE_ASC&tenantId=spoof&unknown=drop",
    );
    const backendQuery = toBackendProductsQuery(parsed.state, 99);
    expect(backendQuery).toEqual({
      category: "outerwear",
      attr: ["fit:regular"],
      minPrice: 100000,
      maxPrice: 350000,
      sort: "PRICE_ASC",
      limit: 24,
    });

    const res = await fetchCatalogProducts(
      { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
      parsed.state,
    );
    expect(res.status).toBe("OK");
    if (res.status === "OK") {
      expect(res.products).toHaveLength(2);
    }
    expect(capturedRequests).toHaveLength(1);
    expect(capturedRequests[0]?.signedHost).toBe("kitroom.commerceos.local");
    expect(capturedRequests[0]?.signature).toBeTruthy();
    expect(capturedRequests[0]?.url).not.toContain("tenantId");
    expect(capturedRequests[0]?.url).not.toContain("unknown");
  });

  it("isolates concurrent tenant requests without cross-tenant header leakage", async () => {
    const [kitRes, loomRes] = await Promise.all([
      fetchCatalogProducts(
        { headers: new Headers({ host: "kitroom.commerceos.local" }), env: TEST_ENV },
        EMPTY_CATALOG_STATE,
      ),
      fetchCatalogProducts(
        { headers: new Headers({ host: "loomcraft.commerceos.local" }), env: TEST_ENV },
        EMPTY_CATALOG_STATE,
      ),
    ]);

    expect(kitRes.status).toBe("OK");
    expect(loomRes.status).toBe("OK");
    if (kitRes.status === "OK" && loomRes.status === "OK") {
      expect(kitRes.products[0]?.title).toContain("Pro Training Knit Top");
      expect(loomRes.products[0]?.title).toContain("Heavyweight Market Tote");
    }
  });

  it("distinguishes empty catalog, invalid cursor, rate limiting, backend outage, and unknown storefront", async () => {
    const kitHeaders = new Headers({ host: "kitroom.commerceos.local" });

    const emptyRes = await fetchCatalogProducts(
      { headers: kitHeaders, env: TEST_ENV },
      { ...EMPTY_CATALOG_STATE, category: "empty-probe" },
    );
    expect(emptyRes).toEqual({
      status: "OK",
      products: [],
      nextCursor: null,
      hasMore: false,
    });

    const invalidCursorRes = await fetchCatalogProducts(
      { headers: kitHeaders, env: TEST_ENV },
      { ...EMPTY_CATALOG_STATE, cursor: "tampered-cursor" },
    );
    expect(invalidCursorRes.status).toBe("INVALID_QUERY");
    if (invalidCursorRes.status === "INVALID_QUERY") {
      expect(invalidCursorRes.reason).toBe("INVALID_CURSOR");
    }

    const rateLimitRes = await fetchCatalogProducts(
      { headers: kitHeaders, env: TEST_ENV },
      { ...EMPTY_CATALOG_STATE, category: "rate-limit-probe" },
    );
    expect(rateLimitRes.status).toBe("RATE_LIMITED");
    if (rateLimitRes.status === "RATE_LIMITED") {
      expect(rateLimitRes.retryAfterSeconds).toBe(12);
    }

    const outageRes = await fetchCatalogProducts(
      { headers: kitHeaders, env: TEST_ENV },
      { ...EMPTY_CATALOG_STATE, category: "outage-probe" },
    );
    expect(outageRes.status).toBe("ERROR");

    const unknownRes = await fetchCatalogProducts(
      { headers: new Headers({ host: "unknown.commerceos.local" }), env: TEST_ENV },
      EMPTY_CATALOG_STATE,
    );
    expect(unknownRes.status).toBe("UNAVAILABLE");
  });
});
