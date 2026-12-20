// @vitest-environment node
import crypto from "node:crypto";
import { http, HttpResponse } from "msw";
import { setupServer } from "msw/node";
import { afterAll, afterEach, beforeAll, describe, expect, it } from "vitest";
import type { PublicProductDetail } from "@commerceos/api-client";
import type { ServerStorefrontEnv } from "../lib/config/env.server";
import {
  HEADER_INTERNAL_HOST,
  HEADER_INTERNAL_SIGNATURE,
  HEADER_INTERNAL_TIMESTAMP,
  verifyInternalTenantHostSignature,
} from "../lib/security/hmac";
import { fetchPublishedProductDetail } from "../lib/storefront/product-detail";
import { adaptProductDetail, buildProductDetailHref } from "../lib/storefront/product-presentation";
import {
  KITROOM_MEDIA_ID_1,
  KITROOM_MEDIA_ID_2,
  LOOMCRAFT_MEDIA_ID_1,
} from "./fixtures/storefront-fixtures";

const TEST_HMAC_SECRET_B64 = crypto.randomBytes(32).toString("base64");

const TEST_ENV: ServerStorefrontEnv = {
  nodeEnv: "test",
  backendOrigin: "http://127.0.0.1:8080",
  internalHmacSecret: TEST_HMAC_SECRET_B64,
  trustForwardedHost: false,
  trustedProxyHosts: [],
  baseDomain: "commerceos.local",
  requestTimeoutMs: 5000,
};

const mswServer = setupServer();

beforeAll(() => mswServer.listen());
afterEach(() => mswServer.resetHandlers());
afterAll(() => mswServer.close());

function makeBackendProduct(overrides: Partial<PublicProductDetail> = {}): PublicProductDetail {
  return {
    id: "11111111-1111-4111-8111-111111111111",
    slug: "meridian-track-shell-jacket",
    title: "Meridian Track Shell Jacket",
    description: "Wind-resistant woven outer layer.",
    countryOfOrigin: "IN",
    codAllowed: false,
    minPricePaise: 329900,
    maxPricePaise: 369900,
    compareAtPaise: undefined,
    currency: "INR",
    images: [
      {
        mediaId: KITROOM_MEDIA_ID_1,
        url: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
        altText: "Meridian jacket front view",
        contentType: "image/jpeg",
        width: 640,
        height: 800,
        sortOrder: 0,
      },
    ],
    variants: [
      {
        id: "22222222-2222-4222-8222-222222222221",
        sku: "KR-MTSJ-M",
        optionSignature: "SIZE:M",
        pricePaise: 329900,
        currency: "INR",
        weightG: 480,
        inStock: true,
        options: [],
      },
      {
        id: "22222222-2222-4222-8222-222222222222",
        sku: "KR-MTSJ-L",
        optionSignature: "SIZE:L",
        pricePaise: 369900,
        currency: "INR",
        weightG: 510,
        inStock: false,
        options: [],
      },
    ],
    categories: [
      {
        id: "33333333-3333-4333-8333-333333333331",
        slug: "outerwear",
        title: "Outerwear",
        sortOrder: 1,
        depth: 0,
      },
    ],
    attributes: [
      {
        attributeCode: "fit",
        attributeLabel: "Fit",
        valueCode: "regular",
        valueLabel: "Regular",
      },
    ],
    addons: [],
    publishedAt: "2026-12-18T10:00:00Z",
    ...overrides,
  };
}

describe("Phase 8D.1 product detail adapter and signed SSR retrieval", () => {
  it("adapts published product DTO, fails closed on omitted stock, and preserves media filtering", () => {
    expect(buildProductDetailHref("meridian-track-shell-jacket")).toBe(
      "/products/meridian-track-shell-jacket",
    );
    expect(buildProductDetailHref("../secret")).toBe("/products");

    const adapted = adaptProductDetail(
      makeBackendProduct({
        images: [
          {
            mediaId: KITROOM_MEDIA_ID_2,
            url: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_2}`,
            altText: "Secondary angle",
            contentType: "image/jpeg",
            width: 640,
            height: 800,
            sortOrder: 2,
          },
          {
            mediaId: KITROOM_MEDIA_ID_1,
            url: "https://evil.example/hijack.jpg",
            altText: "Evil external URL",
            contentType: "image/jpeg",
            width: 640,
            height: 800,
            sortOrder: 0,
          },
        ],
        variants: [
          {
            id: "22222222-2222-4222-8222-222222222221",
            sku: "KR-MTSJ-M",
            optionSignature: "SIZE:M",
            pricePaise: 329900,
            currency: "INR",
            weightG: 480,
            inStock: undefined,
            options: [],
          },
        ],
      }),
    );

    expect(adapted).not.toBeNull();
    expect(adapted!.countryOfOriginLabel).toBe("India");
    expect(adapted!.images).toHaveLength(1);
    expect(adapted!.images[0]!.mediaId).toBe(KITROOM_MEDIA_ID_2);
    expect(adapted!.variants[0]!.inStock).toBe(false);
    expect(adapted!.anyVariantInStock).toBe(false);
  });

  it("retrieves host-bound products via HMAC signature and isolates identical slugs across tenants", async () => {
    const seenHosts: string[] = [];

    mswServer.use(
      http.get(
        "http://127.0.0.1:8080/api/v1/storefront/products/shared-signature-piece",
        ({ request }) => {
          const rawHost = request.headers.get(HEADER_INTERNAL_HOST) ?? "";
          const rawTimestamp = request.headers.get(HEADER_INTERNAL_TIMESTAMP) ?? "";
          const rawSignature = request.headers.get(HEADER_INTERNAL_SIGNATURE) ?? "";
          const verified = verifyInternalTenantHostSignature({
            base64Secret: TEST_HMAC_SECRET_B64,
            method: "GET",
            requestUriPath: "/api/v1/storefront/products/shared-signature-piece",
            rawHost,
            rawTimestamp,
            rawSignature,
          });
          if (!verified) {
            return HttpResponse.json({ code: "INVALID_HMAC" }, { status: 403 });
          }

          seenHosts.push(rawHost);
          if (rawHost === "kitroom.commerceos.local") {
            return HttpResponse.json(
              makeBackendProduct({
                slug: "shared-signature-piece",
                title: "Kitroom Signature Piece",
              }),
            );
          }
          return HttpResponse.json(
            makeBackendProduct({
              id: "99999999-9999-4999-8999-999999999999",
              slug: "shared-signature-piece",
              title: "Loomcraft Signature Piece",
              images: [
                {
                  mediaId: LOOMCRAFT_MEDIA_ID_1,
                  url: `/api/v1/storefront/media/${LOOMCRAFT_MEDIA_ID_1}`,
                  altText: "Loomcraft linen",
                  contentType: "image/jpeg",
                  width: 640,
                  height: 800,
                  sortOrder: 0,
                },
              ],
            }),
          );
        },
      ),
    );

    const [kitRes, loomRes] = await Promise.all([
      fetchPublishedProductDetail(
        { headers: new Headers({ host: "kitroom.commerceos.local:3000" }), env: TEST_ENV },
        "shared-signature-piece",
      ),
      fetchPublishedProductDetail(
        { headers: new Headers({ host: "loomcraft.commerceos.local:3000" }), env: TEST_ENV },
        "shared-signature-piece",
      ),
    ]);

    expect(seenHosts).toContain("kitroom.commerceos.local");
    expect(seenHosts).toContain("loomcraft.commerceos.local");
    expect(kitRes.status).toBe("OK");
    expect(loomRes.status).toBe("OK");
    if (kitRes.status === "OK" && loomRes.status === "OK") {
      expect(kitRes.product.title).toBe("Kitroom Signature Piece");
      expect(loomRes.product.title).toBe("Loomcraft Signature Piece");
      expect(kitRes.product.images[0]!.mediaId).toBe(KITROOM_MEDIA_ID_1);
      expect(loomRes.product.images[0]!.mediaId).toBe(LOOMCRAFT_MEDIA_ID_1);
    }
  });

  it("handles missing/draft 404, invalid traversal slugs without calling backend, and 503 outage safely", async () => {
    let backendCalledForInvalid = false;
    mswServer.use(
      http.get("http://127.0.0.1:8080/api/v1/storefront/products/:slug", ({ request, params }) => {
        if (request.headers.get(HEADER_INTERNAL_HOST) === "evil.attacker.example") {
          return HttpResponse.json({ code: "TENANCY_NOT_RESOLVED" }, { status: 403 });
        }
        if (params.slug === "service-down") {
          return HttpResponse.json({ code: "SERVICE_UNAVAILABLE" }, { status: 503 });
        }
        if (params.slug === "draft-hidden") {
          return HttpResponse.json({ code: "NOT_FOUND" }, { status: 404 });
        }
        backendCalledForInvalid = true;
        return HttpResponse.json({ code: "NOT_FOUND" }, { status: 404 });
      }),
    );

    const kitHeaders = new Headers({ host: "kitroom.commerceos.local:3000" });

    const traversal = await fetchPublishedProductDetail(
      { headers: kitHeaders, env: TEST_ENV },
      "../admin",
    );
    expect(traversal).toEqual({ status: "NOT_FOUND" });
    expect(backendCalledForInvalid).toBe(false);

    const draft = await fetchPublishedProductDetail(
      { headers: kitHeaders, env: TEST_ENV },
      "draft-hidden",
    );
    expect(draft).toEqual({ status: "NOT_FOUND" });

    const outage = await fetchPublishedProductDetail(
      { headers: kitHeaders, env: TEST_ENV },
      "service-down",
    );
    expect(outage).toEqual({ status: "ERROR", httpStatus: 503 });

    const badHost = await fetchPublishedProductDetail(
      { headers: new Headers({ host: "evil.attacker.example" }), env: TEST_ENV },
      "meridian-track-shell-jacket",
    );
    expect(badHost).toEqual({ status: "UNAVAILABLE" });
  });
});
