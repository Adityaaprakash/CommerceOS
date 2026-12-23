import { render, screen, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { CheckoutOrderSummary } from "../components/checkout/CheckoutOrderSummary";
import { StorefrontCartIndicator } from "../components/layout/StorefrontCartIndicator";
import { CustomizationSummary } from "../components/product/CustomizationSummary";
import { ProductGallery } from "../components/product/ProductGallery";
import { ProductSizeGuide } from "../components/product/ProductSizeGuide";
import { SearchSuggestionItem } from "../components/search/SearchSuggestionItem";
import type { CartSnapshot } from "../lib/cart/cart-contract";
import type { CheckoutQuoteResponse } from "../lib/checkout/checkout-contract";
import type { LocalCustomizationSummary } from "../lib/storefront/product-customization";
import type { ProductGalleryImageModel } from "../lib/storefront/product-detail-types";
import type { SizeGuideModel } from "../lib/storefront/size-guide";

vi.mock("../components/cart/CartProvider", () => ({
  useCart: () => ({
    cartStatus: "READY",
    totalUnits: 2,
    isMutating: false,
    drawerOpen: false,
    openDrawer: vi.fn(),
  }),
}));

describe("Phase 8G.3 automated accessibility remediation regressions", () => {
  it("G39: renders SearchSuggestionItem option without nested interactive controls", () => {
    const { container } = render(
      <ul role="listbox" aria-label="Suggestions">
        <SearchSuggestionItem
          id="opt-0"
          isActive={true}
          onSelect={vi.fn()}
          onHover={vi.fn()}
          suggestion={{
            productId: "prod-1",
            slug: "aero-knit-top",
            targetHref: "/products/aero-knit-top",
            title: "Aero Knit Top",
            matchedSku: "KR-AKT-M",
            suggestionType: "PRODUCT",
            formattedPrice: "₹1,999.00",
            thumbnail: null,
          }}
        />
      </ul>,
    );

    const option = screen.getByRole("option", { name: /Aero Knit Top/i });
    expect(option).toHaveAttribute("aria-selected", "true");
    expect(container.querySelector('[role="option"] button')).toBeNull();
    expect(container.querySelector('[role="option"] a')).toBeNull();
  });

  it("G44: avoids conflicting aria-label override on populated cart indicator to satisfy WCAG 2.5.3", () => {
    render(<StorefrontCartIndicator />);
    const button = screen.getByRole("button", { name: /Shopping\s+Bag\s+2\s+items/i });
    expect(button).not.toHaveAttribute("aria-label");
    expect(button.textContent).toContain("Bag");
    expect(button.textContent).toContain("2");
  });

  it("G42: aligns visible ProductGallery button text with accessible names", () => {
    const images: ProductGalleryImageModel[] = [
      {
        mediaId: "m-1",
        src: "/api/v1/storefront/media/11111111-1111-4111-8111-111111111111",
        alt: "Front angle",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        variantId: null,
        sortOrder: 0,
      },
      {
        mediaId: "m-2",
        src: "/api/v1/storefront/media/22222222-2222-4222-8222-222222222222",
        alt: "Back angle",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        variantId: null,
        sortOrder: 1,
      },
    ];
    render(<ProductGallery productTitle="Meridian Jacket" images={images} />);
    const enlarge = screen.getByRole("button", { name: "View larger image: Front angle" });
    expect(enlarge.textContent).toContain("View larger");
    const prevButtons = screen.getAllByRole("button", { name: "Previous product image" });
    const mobilePrev = prevButtons.find((btn) => btn.textContent?.trim().length);
    expect(mobilePrev?.textContent?.trim()).toBe("Previous");
  });

  it("G43/G57: uses high-contrast ink-muted tokens on surface-subtle in CustomizationSummary and ProductSizeGuide", () => {
    const summary: LocalCustomizationSummary = {
      baseUnitPricePaise: 199900,
      addonUnitDeltaPaise: 15000,
      configuredUnitPricePaise: 214900,
      quantity: 2,
      lineSubtotalPaise: 429800,
      overflow: false,
      lines: [],
    };
    const { container } = render(
      <CustomizationSummary summary={summary} previewStatus="VERIFIED" />,
    );
    expect(container.querySelector(".text-ink-subtle")).toBeNull();
    expect(screen.getByText("Configuration summary")).toHaveClass("text-ink-muted");

    const sizeGuide: SizeGuideModel = {
      sourceUnit: "CM",
      columns: [{ key: "chest", label: "Chest" }],
      rows: [{ label: "M", values: { chest: 100 } }],
      fitNotes: "Regular fit.",
    };
    render(<ProductSizeGuide productTitle="Meridian Jacket" sizeGuide={sizeGuide} />);
    screen.getByRole("button", { name: /Size guide/i }).click();
    return screen.findByRole("dialog").then((dialog) => {
      const headers = within(dialog).getAllByRole("columnheader");
      expect(headers.length).toBeGreaterThanOrEqual(2);
      for (const th of headers) {
        expect(th).toHaveClass("text-ink-muted");
        expect(th).not.toHaveClass("text-ink-subtle");
      }
    });
  });

  it("G45/G46: keeps CheckoutOrderSummary <dl> valid without nested non-dt/dd breakdown boxes", () => {
    const cart: CartSnapshot = {
      cartId: "cart-1",
      guestCart: true,
      version: 1,
      status: "ACTIVE",
      expiresAt: null,
      appliedCouponCode: null,
      coupon: null,
      totalUnits: 1,
      gstRegistrationType: "REGULAR",
      pricingMode: "TAX_EXCLUSIVE",
      pricingAuthoritativeEstimate: false,
      warnings: [],
      items: [
        {
          itemId: "item-1",
          productId: "p-1",
          productSlug: "meridian-jacket",
          productTitle: "Meridian Jacket",
          variantId: "v-1",
          sku: "KR-MJ-M",
          optionSignature: "Size: M",
          quantity: 1,
          configurationHash: "cfg-1",
          selections: [],
          baseUnitPrice: { currency: "INR", amountMinor: 200000 },
          addonUnitDelta: { currency: "INR", amountMinor: 0 },
          configuredUnitPrice: { currency: "INR", amountMinor: 200000 },
          lineSubtotal: { currency: "INR", amountMinor: 200000 },
          lineDiscount: { currency: "INR", amountMinor: 0 },
          estimatedLineTax: { currency: "INR", amountMinor: 24000 },
          estimatedLineTotal: { currency: "INR", amountMinor: 224000 },
          available: true,
          availableQuantity: 5,
          version: 1,
        },
      ],
      merchandiseSubtotal: { currency: "INR", amountMinor: 200000 },
      discountTotal: { currency: "INR", amountMinor: 0 },
      estimatedTaxTotal: { currency: "INR", amountMinor: 24000 },
      estimatedGrandTotal: { currency: "INR", amountMinor: 224000 },
    };
    const quote: CheckoutQuoteResponse = {
      quoteId: "q-1",
      cartId: "cart-1",
      cartVersion: 1,
      currency: "INR",
      paymentMethod: "COD",
      merchandiseSubtotal: { currency: "INR", amountMinor: 200000 },
      merchandiseDiscount: { currency: "INR", amountMinor: 0 },
      shippingBeforeDiscount: { currency: "INR", amountMinor: 10000 },
      shippingDiscount: { currency: "INR", amountMinor: 0 },
      shippingPayable: { currency: "INR", amountMinor: 10000 },
      codPayable: { currency: "INR", amountMinor: 4900 },
      totalTaxableAmount: { currency: "INR", amountMinor: 214900 },
      totalGst: { currency: "INR", amountMinor: 25788 },
      grandTotalPayable: { currency: "INR", amountMinor: 240688 },
      gstBreakdown: {
        supplyType: "INTRA_STATE",
        taxInclusivePricing: false,
        cgst: { currency: "INR", amountMinor: 12894 },
        sgst: { currency: "INR", amountMinor: 12894 },
        utgst: { currency: "INR", amountMinor: 0 },
        igst: { currency: "INR", amountMinor: 0 },
      },
      createdAt: "2026-12-23T00:00:00Z",
      expiresAt: "2026-12-23T00:15:00Z",
    };

    const { container } = render(
      <CheckoutOrderSummary cart={cart} mediaByItemId={{}} quote={quote} isQuoteCurrent={true} />,
    );
    const dl = container.querySelector("dl");
    expect(dl).not.toBeNull();
    for (const child of Array.from(dl!.children)) {
      expect(child.tagName).toBe("DIV");
      const innerTags = Array.from(child.children).map((el) => el.tagName);
      expect(innerTags).toEqual(["DT", "DD"]);
    }
    expect(screen.getByText(/CGST:/i)).toBeVisible();
    expect(screen.getByText(/SGST:/i)).toBeVisible();
  });
});
