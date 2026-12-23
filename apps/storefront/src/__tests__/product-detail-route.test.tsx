import { render, screen, within } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import {
  KITROOM_CONFIG_FIXTURE,
  KITROOM_MEDIA_ID_1,
  LOOMCRAFT_CONFIG_FIXTURE,
  LOOMCRAFT_MEDIA_ID_1,
} from "./fixtures/storefront-fixtures";
import type { StorefrontBootstrapResult } from "../lib/tenant/bootstrap";
import type { SsrShopperSession } from "../lib/tenant/session-resolver";
import type { StorefrontProductDetailLoadResult } from "../lib/storefront/product-detail-types";

const mockNotFound = vi.fn(() => {
  throw new Error("NEXT_NOT_FOUND");
});

const mockHeaders = vi.fn(async () => new Headers({ host: "kitroom.commerceos.local:3000" }));
const mockBootstrap = vi.fn<() => Promise<StorefrontBootstrapResult>>();
const mockSession = vi.fn<() => Promise<SsrShopperSession>>();
const mockFetchProduct =
  vi.fn<(ctx: unknown, slug: string) => Promise<StorefrontProductDetailLoadResult>>();

vi.mock("next/navigation", () => ({
  notFound: () => mockNotFound(),
  useRouter: () => ({
    push: vi.fn(),
    replace: vi.fn(),
    refresh: vi.fn(),
    prefetch: vi.fn(),
    back: vi.fn(),
    forward: vi.fn(),
  }),
  useSearchParams: () => new URLSearchParams(),
}));

vi.mock("next/headers", () => ({
  headers: () => mockHeaders(),
}));

vi.mock("../lib/config/env.server", () => ({
  assertServerRuntime: () => {},
  loadServerStorefrontEnv: () => ({
    nodeEnv: "test",
    backendOrigin: "http://127.0.0.1:8080",
    internalHmacSecret: "test-placeholder-secret",
    trustForwardedHost: false,
    trustedProxyHosts: [],
    baseDomain: "commerceos.local",
    requestTimeoutMs: 5000,
  }),
}));

vi.mock("../lib/security/csp", () => ({
  extractRequestCspNonce: () => "nonce-8d1-test",
  resolvePageStyleDelivery: () => ({
    cspNonce: "nonce-8d1-test",
    themeStylesheetHref: "/storefront-theme.css",
  }),
}));

vi.mock("../lib/security/csrf", () => ({
  resolveRequestScheme: () => "http",
}));

vi.mock("../lib/tenant/bootstrap", () => ({
  resolveStorefrontBootstrap: () => mockBootstrap(),
}));

vi.mock("../lib/tenant/session-resolver", () => ({
  resolveSsrShopperSession: () => mockSession(),
}));

vi.mock("../lib/storefront/product-detail", () => ({
  fetchPublishedProductDetail: (ctx: unknown, slug: string) => mockFetchProduct(ctx, slug),
}));

import ProductDetailPage, { generateMetadata } from "../app/products/[slug]/page";

describe("Phase 8D.1 /products/[slug] SSR route, metadata, availability & 404/outage handling", () => {
  beforeEach(() => {
    mockNotFound.mockClear();
    mockHeaders.mockResolvedValue(
      new Headers({
        host: "kitroom.commerceos.local:3000",
        "x-csp-nonce": "nonce-8d1-test",
      }),
    );
    mockBootstrap.mockResolvedValue({
      status: "PUBLISHED",
      host: "kitroom.commerceos.local",
      port: 3000,
      config: KITROOM_CONFIG_FIXTURE,
    });
    mockSession.mockResolvedValue({
      status: "AUTHENTICATED",
      shopper: {
        displayName: "Asha QA",
        emailMasked: "a***@kitroom.example",
        emailVerified: true,
      },
    });
    mockFetchProduct.mockResolvedValue({
      status: "OK",
      product: {
        id: "11111111-1111-4111-8111-111111111111",
        slug: "meridian-track-shell-jacket",
        href: "/products/meridian-track-shell-jacket",
        title: "Meridian Track Shell Jacket",
        description: "Wind-resistant woven outer layer.",
        descriptionDocument: {
          blocks: [
            {
              type: "paragraph",
              children: [{ type: "text", value: "Wind-resistant woven outer layer." }],
            },
          ],
          truncated: false,
        },
        countryOfOriginCode: "IN",
        countryOfOriginLabel: "India",
        codAllowed: false,
        publishedAt: "2026-12-18T10:00:00Z",
        priceSummary: {
          currency: "INR",
          minAmountMinor: 329900,
          maxAmountMinor: 369900,
          isRange: true,
          compareAtMinor: null,
          formattedPrice: "From ₹3,299.00",
          formattedCompareAt: null,
        },
        images: [
          {
            mediaId: KITROOM_MEDIA_ID_1,
            variantId: null,
            src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
            alt: "Meridian shell jacket front",
            width: 640,
            height: 800,
            contentType: "image/jpeg",
            sortOrder: 0,
          },
        ],
        variants: [
          {
            id: "22222222-2222-4222-8222-222222222221",
            sku: "KR-MTSJ-M",
            optionSignature: "SIZE:M",
            price: {
              currency: "INR",
              amountMinor: 329900,
              compareAtMinor: null,
              formattedPrice: "₹3,299.00",
              formattedCompareAt: null,
            },
            weightG: 480,
            options: [],
            inStock: true,
            media: [],
          },
          {
            id: "22222222-2222-4222-8222-222222222222",
            sku: "KR-MTSJ-L",
            optionSignature: "SIZE:L",
            price: {
              currency: "INR",
              amountMinor: 369900,
              compareAtMinor: null,
              formattedPrice: "₹3,699.00",
              formattedCompareAt: null,
            },
            weightG: 510,
            options: [],
            inStock: false,
            media: [],
          },
        ],
        variantAxes: [],
        categories: [{ id: "c1", slug: "outerwear", title: "Outerwear" }],
        attributes: [{ code: "fit", label: "Fit", values: ["Regular"] }],
        sizeGuide: null,
        addons: [],
        anyVariantInStock: true,
      },
    });
  });

  it("renders SSR product detail page with breadcrumb, variants availability, and preserved shopper session", async () => {
    const metadata = await generateMetadata({
      params: Promise.resolve({ slug: "meridian-track-shell-jacket" }),
    });
    expect(metadata.title).toEqual({
      absolute: "Meridian Track Shell Jacket | Kitroom Apparel",
    });
    expect(metadata.alternates?.canonical).toBe(
      "http://kitroom.commerceos.local:3000/products/meridian-track-shell-jacket",
    );
    expect(metadata.robots).toEqual({ index: false, follow: false });

    const tree = await ProductDetailPage({
      params: Promise.resolve({ slug: "meridian-track-shell-jacket" }),
    });
    render(tree);

    expect(
      screen.getByRole("heading", { level: 1, name: "Meridian Track Shell Jacket" }),
    ).toBeInTheDocument();
    expect(screen.getByText("From ₹3,299.00")).toBeInTheDocument();
    expect(screen.getByText("SKU KR-MTSJ-M")).toBeInTheDocument();
    expect(screen.getByText("SKU KR-MTSJ-L")).toBeInTheDocument();
    expect(screen.getAllByText("In stock").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("Out of stock")).toBeInTheDocument();
    expect(screen.getByText("India")).toBeInTheDocument();
    expect(screen.getByText("Asha QA")).toBeInTheDocument();
  });

  it("renders an out-of-stock published product without conflating it with 404 and supports Loomcraft branding", async () => {
    mockHeaders.mockResolvedValueOnce(new Headers({ host: "loomcraft.commerceos.local:3000" }));
    mockBootstrap.mockResolvedValueOnce({
      status: "PUBLISHED",
      host: "loomcraft.commerceos.local",
      port: 3000,
      config: LOOMCRAFT_CONFIG_FIXTURE,
    });
    mockSession.mockResolvedValueOnce({ status: "ANONYMOUS" });
    mockFetchProduct.mockResolvedValueOnce({
      status: "OK",
      product: {
        id: "99999999-9999-4999-8999-999999999999",
        slug: "natural-loom-tote",
        href: "/products/natural-loom-tote",
        title: "18oz Natural Loom Tote",
        description: null,
        descriptionDocument: { blocks: [], truncated: false },
        countryOfOriginCode: null,
        countryOfOriginLabel: null,
        codAllowed: true,
        publishedAt: "2026-12-18T10:00:00Z",
        priceSummary: {
          currency: "INR",
          minAmountMinor: 165000,
          maxAmountMinor: 165000,
          isRange: false,
          compareAtMinor: 195000,
          formattedPrice: "₹1,650.00",
          formattedCompareAt: "₹1,950.00",
        },
        images: [
          {
            mediaId: LOOMCRAFT_MEDIA_ID_1,
            variantId: null,
            src: `/api/v1/storefront/media/${LOOMCRAFT_MEDIA_ID_1}`,
            alt: "Loom Tote",
            width: 640,
            height: 800,
            contentType: "image/jpeg",
            sortOrder: 0,
          },
        ],
        variants: [
          {
            id: "88888888-8888-4888-8888-888888888881",
            sku: "LC-NLT-18OZ",
            optionSignature: "SIZE:STANDARD",
            price: {
              currency: "INR",
              amountMinor: 165000,
              compareAtMinor: 195000,
              formattedPrice: "₹1,650.00",
              formattedCompareAt: "₹1,950.00",
            },
            weightG: 520,
            options: [],
            inStock: false,
            media: [],
          },
        ],
        variantAxes: [],
        categories: [],
        attributes: [],
        sizeGuide: null,
        addons: [],
        anyVariantInStock: false,
      },
    });

    const tree = await ProductDetailPage({
      params: Promise.resolve({ slug: "natural-loom-tote" }),
    });
    render(tree);

    expect(
      screen.getByRole("heading", { level: 1, name: "18oz Natural Loom Tote" }),
    ).toBeInTheDocument();
    expect(screen.getAllByText("₹1,650.00").length).toBeGreaterThanOrEqual(1);
    expect(screen.getByText("₹1,950.00")).toBeInTheDocument();
    const priceRow = document.querySelector('[data-slot="pdp-price-and-stock"]') as HTMLElement;
    expect(within(priceRow).getByText("Out of stock")).toBeInTheDocument();
    expect(screen.getByText(/This item is currently out of stock/i)).toBeInTheDocument();
    expect(screen.queryByText("Country of origin")).not.toBeInTheDocument();
    expect(mockNotFound).not.toHaveBeenCalled();
  });

  it("triggers HTTP 404 for missing/invalid products and renders StorefrontServiceErrorView on backend error", async () => {
    mockFetchProduct.mockResolvedValueOnce({ status: "NOT_FOUND" });
    await expect(
      ProductDetailPage({ params: Promise.resolve({ slug: "missing-slug" }) }),
    ).rejects.toThrow("NEXT_NOT_FOUND");
    expect(mockNotFound).toHaveBeenCalledTimes(1);

    mockFetchProduct.mockResolvedValueOnce({ status: "ERROR", httpStatus: 503 });
    const errorTree = await ProductDetailPage({
      params: Promise.resolve({ slug: "meridian-track-shell-jacket" }),
    });
    render(errorTree);
    expect(screen.getByRole("heading", { level: 1 })).toBeInTheDocument();
  });
});
