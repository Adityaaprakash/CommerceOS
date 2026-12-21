import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import type { CartResponse, StorefrontConfigResponse } from "@commerceos/api-client";
import { CartPageView } from "../components/cart/CartPageView";
import { CartProvider } from "../components/cart/CartProvider";
import { StorefrontLayout } from "../components/layout/StorefrontLayout";
import { ProductDetailView } from "../components/product/ProductDetailView";
import type { CartBootstrapState } from "../lib/cart/cart-contract";
import { adaptCartResponse } from "../lib/cart/cart-contract";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";
import { KITROOM_MEDIA_ID_1 } from "./fixtures/storefront-fixtures";

const KITROOM_CONFIG: StorefrontConfigResponse = {
  merchant: {
    slug: "kitroom",
    displayName: "Kitroom",
    legalName: "Kitroom Apparel Pvt. Ltd.",
    supportEmail: "hello@kitroom.example",
  },
  theme: {
    id: "1",
    presetCode: "EDITORIAL_DEFAULT",
    revision: 1,
    settings: {
      brandName: "Kitroom Apparel",
      accentColor: "#171717",
      onAccentColor: "#FFFFFF",
      fontPreset: "GEIST",
      layoutPreset: "EDITORIAL",
      navigation: [{ label: "Shop", href: "/products" }],
      footer: { tagline: "Matchday apparel", showPolicyLinks: true },
    },
  },
  publishedPageSlugs: ["about"],
  categories: [],
  filterableAttributes: [],
};

const VARIANT_ID = "22222222-2222-4222-8222-000000000001";
const ITEM_1 = "bbbbbbbb-bbbb-4bbb-8bbb-000000000001";
const ITEM_2 = "bbbbbbbb-bbbb-4bbb-8bbb-000000000002";

function makeCartDto(overrides: Partial<CartResponse> = {}): CartResponse {
  return {
    cartId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    guestCart: true,
    status: "ACTIVE",
    version: 2,
    totalUnits: 2,
    items: [
      {
        itemId: ITEM_1,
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
      {
        itemId: ITEM_2,
        productId: "33333333-3333-4333-8333-000000000001",
        productTitle: "Aero Training Knit Top",
        productSlug: "aero-training-knit-top",
        variantId: VARIANT_ID,
        sku: "KR-ATKT-M",
        optionSignature: "SIZE:M",
        quantity: 1,
        configurationHash: "sha256:custom-kohli",
        selections: [
          {
            addonId: "11111111-1111-4111-8111-000000000001",
            code: "print_name",
            type: "TEXT",
            labelSnapshot: "Player Name Print",
            normalizedValue: "KOHLI <script>alert(1)</script>",
            unitPriceDeltaPaise: 15000,
          },
          {
            addonId: "11111111-1111-4111-8111-000000000003",
            code: "sleeve_patch",
            type: "OPTION_COMPONENT",
            labelSnapshot: "Woven Sleeve Patch",
            normalizedValue: "true",
            unitPriceDeltaPaise: 9900,
          },
        ],
        baseUnitPrice: { amountMinor: 199900, currency: "INR" },
        addonUnitDelta: { amountMinor: 24900, currency: "INR" },
        configuredUnitPrice: { amountMinor: 224800, currency: "INR" },
        lineSubtotal: { amountMinor: 224800, currency: "INR" },
        lineDiscount: { amountMinor: 0, currency: "INR" },
        estimatedLineTax: { amountMinor: 0, currency: "INR" },
        estimatedLineTotal: { amountMinor: 224800, currency: "INR" },
        available: true,
        availableQuantity: 8,
        version: 1,
      },
    ],
    merchandiseSubtotal: { amountMinor: 424700, currency: "INR" },
    discountTotal: { amountMinor: 0, currency: "INR" },
    estimatedTaxTotal: { amountMinor: 0, currency: "INR" },
    estimatedGrandTotal: { amountMinor: 424700, currency: "INR" },
    warnings: [],
    ...overrides,
  };
}

function makeProduct(): ProductDetailModel {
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
      compareAtMinor: null,
      formattedPrice: "₹1,999.00",
      formattedCompareAt: null,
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
          compareAtMinor: null,
          formattedPrice: "₹1,999.00",
          formattedCompareAt: null,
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
    addons: [],
    anyVariantInStock: true,
  };
}

describe("8E.2 CartDrawer, /cart page, and item management", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("opens CartDrawer from header Bag trigger, restores focus on Escape, and opens after PDP Add to Bag", async () => {
    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/api/v1/auth/csrf")) {
        return new Response(
          JSON.stringify({ csrfToken: "csrf-1", headerName: "X-CSRF-Token", audience: "SHOPPER" }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (url.endsWith("/api/v1/cart/items") && init?.method === "POST") {
        return new Response(JSON.stringify(makeCartDto({ totalUnits: 2 })), {
          status: 200,
          headers: { "content-type": "application/json", etag: '"2"' },
        });
      }
      if (url.includes("/api/v1/storefront/products/aero-training-knit-top")) {
        return new Response(
          JSON.stringify({
            id: "33333333-3333-4333-8333-000000000001",
            slug: "aero-training-knit-top",
            title: "Aero Training Knit Top",
            images: [{ mediaId: KITROOM_MEDIA_ID_1, altText: "Knit Top" }],
          }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      return new Response("{}", { status: 404 });
    });
    vi.stubGlobal("fetch", fetchMock);

    render(
      <StorefrontLayout config={KITROOM_CONFIG} session={{ status: "ANONYMOUS" }}>
        <ProductDetailView product={makeProduct()} brandName="Kitroom Apparel" />
      </StorefrontLayout>,
    );

    const bagTrigger = document.querySelector(
      '[data-slot="header-cart-indicator"]',
    ) as HTMLButtonElement;
    bagTrigger.focus();
    fireEvent.click(bagTrigger);

    const drawer = await screen.findByRole("dialog");
    expect(drawer).toHaveAttribute("aria-modal", "true");
    expect(within(drawer).getByText(/Your shopping bag is empty/i)).toBeInTheDocument();

    fireEvent.keyDown(document, { key: "Escape" });
    expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
    expect(document.activeElement).toBe(bagTrigger);

    // Add to bag opens drawer automatically with authoritative lines
    const addCta = document.querySelector('[data-slot="pdp-purchase-cta"]') as HTMLButtonElement;
    fireEvent.click(addCta);

    const openedDrawer = await screen.findByRole("dialog");
    expect(within(openedDrawer).getByText("2 items in your bag")).toBeInTheDocument();
    expect(within(openedDrawer).getAllByText("Aero Training Knit Top")).toHaveLength(2);
    expect(within(openedDrawer).getByText("KOHLI <script>alert(1)</script>")).toBeInTheDocument();
    expect(within(openedDrawer).getByRole("link", { name: "View full bag" })).toHaveAttribute(
      "href",
      "/cart",
    );
  });

  it("synchronizes /cart page and header count on quantity update, stock error, item removal, and clear bag", async () => {
    const initialDto = makeCartDto();
    const initialBootstrap: CartBootstrapState = {
      status: "READY",
      cart: adaptCartResponse(initialDto),
      needsCookieClear: false,
    };

    const updatedItem1Dto = makeCartDto({
      version: 3,
      totalUnits: 3,
      items: [
        {
          ...initialDto.items![0]!,
          quantity: 2,
          lineSubtotal: { amountMinor: 399800, currency: "INR" },
          estimatedLineTotal: { amountMinor: 399800, currency: "INR" },
        },
        initialDto.items![1]!,
      ],
      merchandiseSubtotal: { amountMinor: 624600, currency: "INR" },
      estimatedGrandTotal: { amountMinor: 624600, currency: "INR" },
    });

    const removedItem1Dto = makeCartDto({
      version: 4,
      totalUnits: 1,
      items: [initialDto.items![1]!],
      merchandiseSubtotal: { amountMinor: 224800, currency: "INR" },
      estimatedGrandTotal: { amountMinor: 224800, currency: "INR" },
    });

    const emptyAfterClearDto = makeCartDto({
      version: 5,
      status: "ACTIVE",
      totalUnits: 0,
      items: [],
      merchandiseSubtotal: { amountMinor: 0, currency: "INR" },
      estimatedGrandTotal: { amountMinor: 0, currency: "INR" },
    });

    const fetchMock = vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = init?.method ?? "GET";
      if (url.endsWith("/api/v1/auth/csrf")) {
        return new Response(
          JSON.stringify({ csrfToken: "csrf-2", headerName: "X-CSRF-Token", audience: "SHOPPER" }),
          { status: 200, headers: { "content-type": "application/json" } },
        );
      }
      if (url.endsWith(`/api/v1/cart/items/${ITEM_1}`) && method === "PATCH") {
        const headers = new Headers(init?.headers);
        expect(headers.get("if-match")).toBe('"2"');
        const body = JSON.parse(String(init?.body ?? "{}")) as { quantity: number };
        if (body.quantity === 3) {
          return new Response(
            JSON.stringify({
              status: 409,
              code: "STOCK_UNAVAILABLE",
              detail: "Requested quantity exceeds currently available stock (2 available).",
            }),
            { status: 409, headers: { "content-type": "application/problem+json" } },
          );
        }
        return new Response(JSON.stringify(updatedItem1Dto), {
          status: 200,
          headers: { "content-type": "application/json", etag: '"3"' },
        });
      }
      if (url.endsWith(`/api/v1/cart/items/${ITEM_1}`) && method === "DELETE") {
        return new Response(JSON.stringify(removedItem1Dto), {
          status: 200,
          headers: { "content-type": "application/json", etag: '"4"' },
        });
      }
      if (url.endsWith("/api/v1/cart") && method === "DELETE") {
        return new Response(JSON.stringify(emptyAfterClearDto), {
          status: 200,
          headers: { "content-type": "application/json", etag: '"5"' },
        });
      }
      return new Response("{}", { status: 404 });
    });
    vi.stubGlobal("fetch", fetchMock);

    render(
      <StorefrontLayout
        config={KITROOM_CONFIG}
        session={{ status: "ANONYMOUS" }}
        initialCart={initialBootstrap}
      >
        <CartPageView
          brandName="Kitroom Apparel"
          initialMediaByItemId={{
            [ITEM_1]: { src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_1}`, alt: "Knit Top" },
          }}
        />
      </StorefrontLayout>,
    );

    const indicator = document.querySelector('[data-slot="header-cart-indicator"]')!;
    expect(indicator).toHaveAttribute("data-cart-count", "2");
    expect(document.querySelectorAll('[data-slot="cart-item-card"]')).toHaveLength(2);
    expect(document.querySelector('[data-slot="cart-merchandise-subtotal"]')).toHaveTextContent(
      "₹4,247.00",
    );

    // Increment item 1 -> 2
    const incButtons = screen.getAllByRole("button", {
      name: "Increase quantity for Aero Training Knit Top",
    });
    fireEvent.click(incButtons[0]!);

    await waitFor(() => {
      expect(indicator).toHaveAttribute("data-cart-count", "3");
      expect(document.querySelector('[data-slot="cart-merchandise-subtotal"]')).toHaveTextContent(
        "₹6,246.00",
      );
    });

    // Remove item 1 -> only customized item 2 remains
    const removeButtons = document.querySelectorAll('[data-slot="cart-remove-action"]');
    fireEvent.click(removeButtons[0]!);

    await waitFor(() => {
      expect(indicator).toHaveAttribute("data-cart-count", "1");
      expect(document.querySelectorAll('[data-slot="cart-item-card"]')).toHaveLength(1);
      expect(document.querySelector('[data-slot="cart-merchandise-subtotal"]')).toHaveTextContent(
        "₹2,248.00",
      );
    });

    // Clear bag via accessible Dialog confirmation -> renders EmptyCartState
    fireEvent.click(document.querySelector('[data-slot="cart-clear-trigger"]')!);
    const confirmDialog = await screen.findByRole("dialog", { name: /Clear shopping bag/i });
    fireEvent.click(within(confirmDialog).getByRole("button", { name: "Clear bag" }));

    await waitFor(() => {
      expect(indicator).toHaveAttribute("data-cart-count", "0");
      expect(screen.getByText(/Your shopping bag is empty/i)).toBeInTheDocument();
    });
  });

  it("keeps unavailable items visible with warning banner, disables checkout, and handles outage state", () => {
    const unavailableItemDto = makeCartDto({
      totalUnits: 1,
      items: [
        {
          ...makeCartDto().items![0]!,
          productSlug: "",
          available: false,
          availableQuantity: 0,
        },
      ],
      warnings: [
        {
          itemId: ITEM_1,
          reasonCode: "PRODUCT_UNPUBLISHED",
          requestedQuantity: 1,
          retainedQuantity: 0,
          message: "Item in cart is no longer available (PRODUCT_UNPUBLISHED).",
        },
      ],
    });

    const { rerender } = render(
      <CartProvider
        initialCart={{
          status: "READY",
          cart: adaptCartResponse(unavailableItemDto),
          needsCookieClear: false,
        }}
      >
        <CartPageView brandName="Kitroom Apparel" />
      </CartProvider>,
    );

    expect(document.querySelector('[data-slot="cart-warning-banner"]')).toHaveTextContent(
      /PRODUCT_UNPUBLISHED/,
    );
    expect(document.querySelector('[data-slot="cart-item-card"]')).toHaveAttribute(
      "data-available",
      "false",
    );
    expect(document.querySelector('[data-slot="cart-checkout-cta"]')).toBeDisabled();
    expect(document.querySelector('[data-slot="cart-checkout-cta"]')).toHaveTextContent(
      /Resolve unavailable items/i,
    );

    rerender(
      <CartProvider
        initialCart={{
          status: "UNAVAILABLE",
          cart: null,
          needsCookieClear: false,
        }}
      >
        <CartPageView brandName="Kitroom Apparel" />
      </CartProvider>,
    );
    expect(document.querySelector('[data-slot="cart-issue-banner"]')).toHaveTextContent(
      /temporarily unavailable/i,
    );
    expect(screen.queryByText(/Your shopping bag is empty/i)).not.toBeInTheDocument();
  });
});
