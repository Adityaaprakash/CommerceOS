// @vitest-environment node

import fs from "node:fs";
import path from "node:path";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import { sanitizeStorefrontHref } from "../lib/navigation/storefront-navigation";
import {
  fetchPublishedCollectionDetail,
  fetchPublishedCollections,
} from "../lib/storefront/collections";
import { fetchPublishedStorefrontPage, fetchStorefrontHomepage } from "../lib/storefront/content";
import { adaptStorefrontMedia } from "../lib/storefront/media";
import {
  adaptPageSections,
  adaptProductCard,
  adaptProductPriceSummary,
  normalizeContentSlug,
} from "../lib/storefront/presentation";
import { fetchPublishedProducts } from "../lib/storefront/products";
import {
  EMPTY_COLLECTION_DETAIL_FIXTURE,
  KITROOM_COLLECTION_DETAIL_FIXTURE,
  KITROOM_COLLECTIONS_PAGE_FIXTURE,
  KITROOM_CONFIG_FIXTURE,
  KITROOM_HOME_PAGE_FIXTURE,
  KITROOM_MEDIA_ID_1,
  KITROOM_PRODUCTS_PAGE_FIXTURE,
  LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE,
  LOOMCRAFT_CONFIG_FIXTURE,
  LOOMCRAFT_HOME_PAGE_FIXTURE,
  LOOMCRAFT_PRODUCTS_PAGE_FIXTURE,
  PRODUCT_MISSING_IMAGE_AND_RANGE_FIXTURE,
  PRODUCT_WITH_COMPARE_AT_FIXTURE,
} from "./fixtures/storefront-fixtures";

const VALID_TEST_SECRET = Buffer.alloc(32, 0x37).toString("base64");
const TEST_ENV: ServerStorefrontEnv = {
  nodeEnv: "test",
  backendOrigin: "http://127.0.0.1:18088",
  internalHmacSecret: VALID_TEST_SECRET,
  baseDomain: "commerceos.local",
  trustForwardedHost: false,
  trustedProxyHosts: [],
  requestTimeoutMs: 5000,
};

const mswServer = setupServer();

beforeAll(() => {
  mswServer.listen({ onUnhandledFrame: "error" });
});

afterEach(() => {
  mswServer.resetHandlers();
});

afterAll(() => {
  mswServer.close();
});

function collectNonTestTsFiles(dir: string): string[] {
  const files: string[] = [];
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) {
      if (entry.name === "__tests__" || entry.name === "node_modules") continue;
      files.push(...collectNonTestTsFiles(full));
    } else if (entry.isFile() && /\.(ts|tsx)$/.test(entry.name)) {
      files.push(full);
    }
  }
  return files;
}

describe("Storefront 8B.1 content adapters, media safety & URL guards", () => {
  it("formats minor-unit INR prices accurately for exact, compare-at, and range pricing", () => {
    const compareAtSummary = adaptProductPriceSummary(PRODUCT_WITH_COMPARE_AT_FIXTURE);
    expect(compareAtSummary).toEqual({
      currency: "INR",
      minAmountMinor: 199900,
      maxAmountMinor: 199900,
      isRange: false,
      compareAtMinor: 249900,
      formattedPrice: "₹1,999.00",
      formattedCompareAt: "₹2,499.00",
    });

    const rangeSummary = adaptProductPriceSummary(PRODUCT_MISSING_IMAGE_AND_RANGE_FIXTURE);
    expect(rangeSummary).toEqual({
      currency: "INR",
      minAmountMinor: 299900,
      maxAmountMinor: 349900,
      isRange: true,
      compareAtMinor: null,
      formattedPrice: "From ₹2,999.00",
      formattedCompareAt: null,
    });

    const invalidZeroCompare = adaptProductPriceSummary({
      ...PRODUCT_WITH_COMPARE_AT_FIXTURE,
      compareAtPaise: 150000,
    });
    expect(invalidZeroCompare?.compareAtMinor).toBeNull();
  });

  it("rejects untrusted external URLs, private API paths, and invalid media payloads", () => {
    expect(sanitizeStorefrontHref("/collections/matchday")).toBe("/collections/matchday");
    expect(sanitizeStorefrontHref("javascript:alert(1)")).toBeNull();
    expect(sanitizeStorefrontHref("data:text/html,xss")).toBeNull();
    expect(sanitizeStorefrontHref("//evil.example/loot")).toBeNull();
    expect(sanitizeStorefrontHref("https://evil.example/redirect")).toBeNull();
    expect(sanitizeStorefrontHref("/api/v1/merchant/orders")).toBeNull();
    expect(sanitizeStorefrontHref("/products/%2e%2e/secret")).toBeNull();
    expect(sanitizeStorefrontHref("/collections\\evil")).toBeNull();

    expect(adaptStorefrontMedia(PRODUCT_WITH_COMPARE_AT_FIXTURE.primaryImage, "Fallback")).toEqual({
      mediaId: KITROOM_MEDIA_ID_1,
      src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
      alt: "Pro Training Knit Top front view",
      width: 800,
      height: 1000,
      contentType: "image/jpeg",
    });

    expect(
      adaptStorefrontMedia(
        {
          mediaId: KITROOM_MEDIA_ID_1,
          url: "https://evil.example/evil.jpg",
          contentType: "image/jpeg",
        },
        "Fallback",
      ),
    ).toBeNull();

    expect(
      adaptStorefrontMedia(
        {
          mediaId: "not-a-uuid",
          url: "/api/v1/storefront/media/not-a-uuid",
          contentType: "image/jpeg",
        },
        "Fallback",
      ),
    ).toBeNull();

    expect(
      adaptStorefrontMedia(
        {
          mediaId: KITROOM_MEDIA_ID_1,
          url: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
          contentType: "image/svg+xml",
        },
        "Fallback",
      ),
    ).toBeNull();
  });

  it("omits unsupported or invalid sections cleanly and preserves sorted section order", () => {
    const adapted = adaptPageSections({
      id: "p1",
      slug: "home",
      title: "Home",
      sections: [
        {
          id: "s-bad-type",
          position: 0,
          schemaVersion: 1,
          type: "UNSUPPORTED_BLOCK" as never,
          props: { html: "<script>alert(1)</script>" },
        },
        {
          id: "s-later",
          position: 5,
          schemaVersion: 1,
          type: "NEW_ARRIVALS",
          props: { heading: "New Arrivals", maxItems: 4 },
        },
        {
          id: "s-xss-hero",
          position: 1,
          schemaVersion: 1,
          type: "HERO",
          props: {
            heading: "<script>alert(1)</script>",
            ctaLabel: "Shop",
            ctaHref: "/products",
          },
        },
        {
          id: "s-hero",
          position: 2,
          schemaVersion: 1,
          type: "HERO",
          props: {
            heading: "Built cleanly",
            ctaLabel: "Evil",
            ctaHref: "javascript:alert(1)",
          },
        },
      ],
    });

    expect(adapted).toEqual([
      {
        id: "s-hero",
        position: 2,
        schemaVersion: 1,
        type: "HERO",
        heading: "Built cleanly",
        subheading: null,
        ctaLabel: null,
        ctaHref: null,
      },
      {
        id: "s-later",
        position: 5,
        schemaVersion: 1,
        type: "NEW_ARRIVALS",
        heading: "New Arrivals",
        maxItems: 4,
      },
    ]);
  });

  it("validates slugs locally and keeps missing images safe on adapted products", () => {
    expect(normalizeContentSlug("Matchday-Essentials")).toBe("matchday-essentials");
    expect(normalizeContentSlug("../merchant/orders")).toBeNull();
    expect(normalizeContentSlug("a")).toBeNull();
    expect(normalizeContentSlug("bad slug!")).toBeNull();

    const missingImgProduct = adaptProductCard(PRODUCT_MISSING_IMAGE_AND_RANGE_FIXTURE);
    expect(missingImgProduct?.primaryImage).toBeNull();
    expect(missingImgProduct?.price?.formattedPrice).toBe("From ₹2,999.00");
  });

  it("ensures production source code never imports __tests__/fixtures", () => {
    const srcRoot = path.resolve(import.meta.dirname, "..");
    const nonTestFiles = collectNonTestTsFiles(srcRoot);
    expect(nonTestFiles.length).toBeGreaterThan(10);
    for (const filePath of nonTestFiles) {
      const contents = fs.readFileSync(filePath, "utf8");
      expect(contents).not.toContain("storefront-fixtures");
    }
  });
});

describe("Storefront 8B.1 MSW signed transport, error differentiation & concurrent isolation", () => {
  it("fetches concurrent Kitroom and Loomcraft homepages with independent signed host headers", async () => {
    mswServer.use(
      http.get("http://127.0.0.1:18088/api/v1/storefront/pages/home", ({ request }) => {
        const host = request.headers.get("x-internal-tenant-host");
        expect(request.headers.get("x-internal-tenant-signature")).toMatch(/^[0-9a-f]{64}$/);
        if (host === "kitroom.commerceos.local") {
          return HttpResponse.json(KITROOM_HOME_PAGE_FIXTURE);
        }
        if (host === "loomcraft.commerceos.local") {
          return HttpResponse.json(LOOMCRAFT_HOME_PAGE_FIXTURE);
        }
        return HttpResponse.json({ code: "TENANCY_NOT_RESOLVED", status: 403 }, { status: 403 });
      }),
      http.get("http://127.0.0.1:18088/api/v1/storefront/collections", ({ request }) => {
        const host = request.headers.get("x-internal-tenant-host");
        return HttpResponse.json(
          host === "loomcraft.commerceos.local"
            ? LOOMCRAFT_COLLECTIONS_PAGE_FIXTURE
            : KITROOM_COLLECTIONS_PAGE_FIXTURE,
        );
      }),
      http.get("http://127.0.0.1:18088/api/v1/storefront/products", ({ request }) => {
        const host = request.headers.get("x-internal-tenant-host");
        return HttpResponse.json(
          host === "loomcraft.commerceos.local"
            ? LOOMCRAFT_PRODUCTS_PAGE_FIXTURE
            : KITROOM_PRODUCTS_PAGE_FIXTURE,
        );
      }),
    );

    const kitHeaders = new Headers({ host: "kitroom.commerceos.local" });
    const loomHeaders = new Headers({ host: "loomcraft.commerceos.local" });

    const [kitHome, loomHome] = await Promise.all([
      fetchStorefrontHomepage({ headers: kitHeaders, env: TEST_ENV }, KITROOM_CONFIG_FIXTURE),
      fetchStorefrontHomepage({ headers: loomHeaders, env: TEST_ENV }, LOOMCRAFT_CONFIG_FIXTURE),
    ]);

    expect(kitHome.status).toBe("OK");
    expect(loomHome.status).toBe("OK");
    if (kitHome.status === "OK" && loomHome.status === "OK") {
      expect(kitHome.model.pageTitle).toBe("Kitroom Apparel");
      expect(kitHome.model.featuredCollections.map((c) => c.slug)).toContain("matchday-essentials");
      expect(kitHome.model.featuredProducts.map((p) => p.slug)).not.toContain(
        "heavyweight-market-tote",
      );

      expect(loomHome.model.pageTitle).toBe("Loomcraft Goods");
      expect(loomHome.model.featuredCollections.map((c) => c.slug)).toEqual(["heritage-weave"]);
      expect(loomHome.model.featuredProducts.map((p) => p.slug)).toEqual([
        "heavyweight-market-tote",
      ]);
    }
  });

  it("distinguishes missing content, empty collection, unavailable tenant, and backend 503 outage", async () => {
    mswServer.use(
      http.get("http://127.0.0.1:18088/api/v1/storefront/collections/training-camp", () => {
        return HttpResponse.json(EMPTY_COLLECTION_DETAIL_FIXTURE);
      }),
      http.get("http://127.0.0.1:18088/api/v1/storefront/collections/matchday-essentials", () => {
        return HttpResponse.json(KITROOM_COLLECTION_DETAIL_FIXTURE);
      }),
      http.get("http://127.0.0.1:18088/api/v1/storefront/collections/missing-col", () => {
        return HttpResponse.json(
          { status: 404, code: "NOT_FOUND", title: "Collection not found" },
          { status: 404 },
        );
      }),
      http.get("http://127.0.0.1:18088/api/v1/storefront/pages/maintenance", () => {
        return HttpResponse.json(
          { status: 503, code: "SERVICE_UNAVAILABLE", title: "Outage" },
          { status: 503 },
        );
      }),
      http.get("http://127.0.0.1:18088/api/v1/storefront/collections", () => {
        return HttpResponse.json({ status: 503, code: "OUTAGE" }, { status: 503 });
      }),
    );

    const headers = new Headers({ host: "kitroom.commerceos.local" });
    const emptyCol = await fetchPublishedCollectionDetail(
      { headers, env: TEST_ENV },
      "training-camp",
    );
    expect(emptyCol.status).toBe("OK");
    if (emptyCol.status === "OK") {
      expect(emptyCol.collection.slug).toBe("training-camp");
      expect(emptyCol.products).toEqual([]);
    }

    const fullCol = await fetchPublishedCollectionDetail(
      { headers, env: TEST_ENV },
      "matchday-essentials",
    );
    expect(fullCol.status).toBe("OK");
    if (fullCol.status === "OK") {
      expect(fullCol.products).toHaveLength(2);
    }

    const missingCol = await fetchPublishedCollectionDetail(
      { headers, env: TEST_ENV },
      "missing-col",
    );
    expect(missingCol).toEqual({ status: "NOT_FOUND" });

    const invalidCol = await fetchPublishedCollectionDetail(
      { headers, env: TEST_ENV },
      "../secret",
    );
    expect(invalidCol).toEqual({ status: "NOT_FOUND" });

    const outagePage = await fetchPublishedStorefrontPage(
      { headers, env: TEST_ENV },
      "maintenance",
    );
    expect(outagePage).toEqual({ status: "ERROR", httpStatus: 503 });

    const outageList = await fetchPublishedCollections({ headers, env: TEST_ENV });
    expect(outageList).toEqual({ status: "ERROR", httpStatus: 503 });

    const spoofedHeaders = new Headers({
      host: "kitroom.commerceos.local",
      "x-tenant-id": "evil-override",
    });
    const rejectedProducts = await fetchPublishedProducts({
      headers: spoofedHeaders,
      env: TEST_ENV,
    });
    expect(rejectedProducts).toEqual({ status: "UNAVAILABLE" });
  });
});
