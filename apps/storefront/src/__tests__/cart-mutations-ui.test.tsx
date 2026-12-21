import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { CartResponse } from "@commerceos/api-client";
import { CartProvider, useCart } from "../components/cart/CartProvider";
import { StorefrontCartIndicator } from "../components/layout/StorefrontCartIndicator";
import { ProductDetailView } from "../components/product/ProductDetailView";
import { createBrowserCartClient } from "../lib/cart/cart-client";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";
import { KITROOM_MEDIA_ID_1 } from "./fixtures/storefront-fixtures";

const ADDON_NAME = "11111111-1111-4111-8111-000000000001";
const VARIANT_ID = "22222222-2222-4222-8222-000000000001";

function buildTestProduct(): ProductDetailModel {
  return {
    id: "33333333-3333-4333-8333-000000000001",
    slug: "aero-training-knit-top",
    href: "/products/aero-training-knit-top",
    title: "Aero Training Knit Top",
    description: "Training top",
    descriptionDocument: { blocks: [], truncated: false },
    countryOfOriginCode: "IN",
    countryOfOriginLabel: "India",
    codAllowed: true,
    publishedAt: "2026-12-18T10:00:00Z",
    priceSummary: {
      currency: "INR",
      minAmountMinor: 199900,
      maxAmountMinor: 199900,
      isRange: false,
      compareAtMinor: 249900,
      formattedPrice: "₹1,999.00",
      formattedCompareAt: "₹2,499.00",
    },
    images: [
      {
        mediaId: KITROOM_MEDIA_ID_1,
        variantId: null,
        src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`,
        alt: "Knit Top",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 0,
      },
    ],
    variants: [
      {
        id: VARIANT_ID,
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        price: {
          currency: "INR",
          amountMinor: 199900,
          compareAtMinor: 249900,
          formattedPrice: "₹1,999.00",
          formattedCompareAt: "₹2,499.00",
        },
        weightG: 240,
        options: [],
        inStock: true,
        media: [],
      },
    ],
    variantAxes: [],
    categories: [],
    attributes: [],
    sizeGuide: null,
    addons: [
      {
        addonId: ADDON_NAME,
        code: "print_name",
        type: "TEXT",
        label: "Player Name Print",
        pricePaise: 15000,
        currency: "INR",
        constraints: {
          required: false,
          minGraphemes: 1,
          maxGraphemes: 14,
          characterClass: "PRINT_LATIN_UPPER_DIGITS",
          uppercaseFold: true,
        },
      },
    ],
    anyVariantInStock: true,
  };
}

function makeCartResponse(overrides: Partial<CartResponse> = {}): CartResponse {
  return {
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    guestCart: true,
    status: "ACTIVE",
    version: 1,
    totalUnits: 1,
    items: [
      {
        itemId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        productId: "33333333-3333-4333-8333-000000000001",
        productTitle: "Aero Training Knit Top",
        productSlug: "aero-training-knit-top",
        variantId: VARIANT_ID,
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        quantity: 1,
        configurationHash: "sha256:plain",
        selections: [],
        baseUnitPrice: { amountMinor: 199900, currency: "INR" },
        addonUnitDelta: { amountMinor: 0, currency: "INR" },
        configuredUnitPrice: { amountMinor: 199900, currency: "INR" },
        lineSubtotal: { amountMinor: 199900, currency: "INR" },
        lineDiscount: { amountMinor: 0, currency: "INR" },
        estimatedLineTax: { amountMinor: 0, currency: "INR" },
        estimatedLineTotal: { amountMinor: 199900, currency: "INR" },
        available: true,
        availableQuantity: 8,
        version: 1,
      },
    ],
    merchandiseSubtotal: { amountMinor: 199900, currency: "INR" },
    discountTotal: { amountMinor: 0, currency: "INR" },
    estimatedTaxTotal: { amountMinor: 0, currency: "INR" },
    estimatedGrandTotal: { amountMinor: 199900, currency: "INR" },
    warnings: [],
    ...overrides,
  };
}

describe("8E.1 PDP Add to Bag, CartProvider concurrency, and Header Indicator", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("connects desktop & mobile Add to Bag to POST /api/v1/cart/items, updates header count, and blocks rapid duplicate clicks", async () => {
    let resolveAdd!: (res: Response) => void;
    const addRequests: Array<Record<string, unknown>> = [];

    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/api/v1/auth/csrf")) {
        return new Response(
          JSON.stringify({
            csrfToken: "csrf-guest-1",
            headerName: "X-CSRF-Token",
            audience: "SHOPPER",
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (url.endsWith("/api/v1/cart/items") && init?.method === "POST") {
        addRequests.push(JSON.parse(String(init.body ?? "{}")) as Record<string, unknown>);
        return new Promise<Response>((resolve) => {
          resolveAdd = resolve;
        });
      }
      return new Response("{}", { status: 404 });
    });

    render(
      <CartProvider
        clientFactory={() =>
          createBrowserCartClient({ fetchImpl: fetchMock as unknown as typeof fetch })
        }
      >
        <StorefrontCartIndicator />
        <ProductDetailView product={buildTestProduct()} brandName="Kitroom" />
      </CartProvider>,
    );

    const indicator = document.querySelector('[data-slot="header-cart-indicator"]')!;
    expect(indicator).toHaveAttribute("data-cart-status", "EMPTY");
    expect(indicator).toHaveAttribute("data-cart-count", "0");

    const desktopCta = document.querySelector(
      '[data-slot="pdp-purchase-cta"]',
    ) as HTMLButtonElement;
    const mobileCta = document.querySelector(
      '[data-slot="sticky-purchase-cta"]',
    ) as HTMLButtonElement;
    expect(desktopCta).toBeEnabled();
    expect(mobileCta).toBeEnabled();

    // Rapid duplicate click + simultaneous mobile CTA click must fire only ONE POST /api/v1/cart/items
    fireEvent.click(desktopCta);
    fireEvent.click(desktopCta);
    fireEvent.click(mobileCta);

    await waitFor(() => {
      expect(addRequests).toHaveLength(1);
    });
    expect(addRequests[0]).toEqual({ variantId: VARIANT_ID, quantity: 1 });
    expect("pricePaise" in addRequests[0]!).toBe(false);

    await act(async () => {
      resolveAdd(
        new Response(JSON.stringify(makeCartResponse({ totalUnits: 1 })), {
          status: 200,
          headers: { "content-type": "application/json", etag: '"1"' },
        }),
      );
    });

    await waitFor(() => {
      expect(indicator).toHaveAttribute("data-cart-status", "READY");
      expect(indicator).toHaveAttribute("data-cart-count", "1");
      expect(document.querySelector('[data-slot="pdp-cart-feedback"]')).toHaveTextContent(
        /Added Aero Training Knit Top/i,
      );
    });
  });

  it("reconciles ambiguous network failures via GET /api/v1/cart without blind mutation retry and handles 412 conflicts", async () => {
    const methodLog: string[] = [];
    let getCount = 0;

    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      methodLog.push(`${method} ${url}`);

      if (url.endsWith("/api/v1/auth/csrf")) {
        return new Response(
          JSON.stringify({
            csrfToken: "csrf-guest-2",
            headerName: "X-CSRF-Token",
            audience: "SHOPPER",
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (url.endsWith("/api/v1/cart/items") && method === "POST") {
        return new Response(
          JSON.stringify({ status: 503, code: "UPSTREAM_BUSY", detail: "Upstream timeout" }),
          { status: 503, headers: { "content-type": "application/json" } },
        );
      }
      if (url.endsWith("/api/v1/cart") && method === "GET") {
        getCount += 1;
        return new Response(JSON.stringify(makeCartResponse({ version: 2, totalUnits: 3 })), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      }
      if (url.includes("/api/v1/cart/items/") && method === "PATCH") {
        return new Response(
          JSON.stringify({
            status: 412,
            code: "PRECONDITION_FAILED",
            detail: "Cart was modified concurrently.",
          }),
          { status: 412, headers: { "content-type": "application/problem+json" } },
        );
      }
      return new Response("{}", { status: 404 });
    });

    function Harness() {
      const { cart, lastError, addToCart, updateItemQuantity } = useCart();
      return (
        <div>
          <span data-testid="units">{cart?.totalUnits ?? "none"}</span>
          <span data-testid="version">{cart?.version ?? 0}</span>
          <span data-testid="err">{lastError?.kind ?? "none"}</span>
          <button
            type="button"
            onClick={() => {
              void addToCart({
                productId: "33333333-3333-4333-8333-000000000001",
                variantId: VARIANT_ID,
                quantity: 1,
                selections: [],
                readiness: "READY_FOR_CART_INTEGRATION",
                serverConfigurationHash: null,
              });
            }}
          >
            Trigger Add
          </button>
          <button
            type="button"
            onClick={() => {
              void updateItemQuantity("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", 4);
            }}
          >
            Trigger Patch
          </button>
        </div>
      );
    }

    render(
      <CartProvider
        clientFactory={() =>
          createBrowserCartClient({ fetchImpl: fetchMock as unknown as typeof fetch })
        }
      >
        <Harness />
      </CartProvider>,
    );

    fireEvent.click(screen.getByRole("button", { name: "Trigger Add" }));
    await waitFor(() => {
      expect(screen.getByTestId("err")).toHaveTextContent("AMBIGUOUS_NETWORK");
      expect(screen.getByTestId("units")).toHaveTextContent("3");
    });
    // POST called only once (no blind retry), reconciled once via GET
    expect(methodLog.filter((m) => m.startsWith("POST"))).toHaveLength(1);
    expect(getCount).toBe(1);

    // 412 version conflict triggers reconciliation GET and reports VERSION_CONFLICT
    fireEvent.click(screen.getByRole("button", { name: "Trigger Patch" }));
    await waitFor(() => {
      expect(screen.getByTestId("err")).toHaveTextContent("VERSION_CONFLICT");
      expect(getCount).toBe(2);
    });
  });

  it("renders unavailable cart state distinctly without falsely claiming an empty cart", () => {
    render(
      <CartProvider initialCart={{ status: "UNAVAILABLE", cart: null, needsCookieClear: false }}>
        <StorefrontCartIndicator />
      </CartProvider>,
    );

    const indicator = document.querySelector('[data-slot="header-cart-indicator"]')!;
    expect(indicator).toHaveAttribute("data-cart-status", "UNAVAILABLE");
    expect(indicator).toHaveAttribute("data-cart-count", "unknown");
    expect(indicator).toHaveAttribute("aria-label", "Shopping bag (service unavailable)");
  });
});
