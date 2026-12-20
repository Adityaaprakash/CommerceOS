import { fireEvent, render, screen, within } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { ProductDetailView } from "../components/product/ProductDetailView";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";
import { KITROOM_MEDIA_ID_1, KITROOM_MEDIA_ID_2 } from "./fixtures/storefront-fixtures";

const ATTR_COLOR = "11111111-1111-4111-8111-111111111111";
const ATTR_SIZE = "22222222-2222-4222-8222-222222222222";
const VAL_OBSIDIAN = "aaaa1111-1111-4111-8111-111111111111";
const VAL_SLATE = "aaaa2222-2222-4222-8222-222222222222";
const VAL_M = "bbbb1111-1111-4111-8111-111111111111";
const VAL_L = "bbbb2222-2222-4222-8222-222222222222";

const VAR_OBSIDIAN_M = "33330001-1111-4111-8111-111111111111";
const VAR_OBSIDIAN_L = "33330002-1111-4111-8111-111111111111";
const VAR_SLATE_M = "33330003-1111-4111-8111-111111111111";

const SLATE_MEDIA_ID = "33333333-3333-4333-8333-333333333333";

function buildInteractiveJacketProduct(): ProductDetailModel {
  return {
    id: "77770001-1111-4111-8111-111111111111",
    slug: "meridian-track-shell-jacket",
    href: "/products/meridian-track-shell-jacket",
    title: "Meridian Track Shell Jacket",
    description: "Wind-resistant outerwear jacket",
    descriptionDocument: {
      blocks: [
        {
          type: "paragraph",
          children: [{ type: "text", value: "Wind-resistant outerwear jacket." }],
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
        alt: "Meridian Obsidian front view",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 0,
      },
      {
        mediaId: KITROOM_MEDIA_ID_2,
        variantId: VAR_OBSIDIAN_M,
        src: `/api/v1/storefront/media/${KITROOM_MEDIA_ID_2}`,
        alt: "Meridian Obsidian M cuff detail",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 1,
      },
      {
        mediaId: SLATE_MEDIA_ID,
        variantId: VAR_SLATE_M,
        src: `/api/v1/storefront/media/${SLATE_MEDIA_ID}`,
        alt: "Meridian Slate colorway studio view",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 2,
      },
    ],
    variants: [
      {
        id: VAR_OBSIDIAN_M,
        sku: "KR-MTSJ-M",
        optionSignature: "COLOR:OBSIDIAN|SIZE:M",
        price: {
          currency: "INR",
          amountMinor: 329900,
          compareAtMinor: null,
          formattedPrice: "₹3,299.00",
          formattedCompareAt: null,
        },
        weightG: 480,
        options: [
          {
            attributeId: ATTR_COLOR,
            attributeCode: "shell_color",
            attributeLabel: "Color",
            attributeValueId: VAL_OBSIDIAN,
            valueCode: "obsidian",
            valueLabel: "Obsidian",
          },
          {
            attributeId: ATTR_SIZE,
            attributeCode: "garment_size",
            attributeLabel: "Size",
            attributeValueId: VAL_M,
            valueCode: "m",
            valueLabel: "M",
          },
        ],
        inStock: true,
        media: [],
      },
      {
        id: VAR_OBSIDIAN_L,
        sku: "KR-MTSJ-L",
        optionSignature: "COLOR:OBSIDIAN|SIZE:L",
        price: {
          currency: "INR",
          amountMinor: 369900,
          compareAtMinor: null,
          formattedPrice: "₹3,699.00",
          formattedCompareAt: null,
        },
        weightG: 510,
        options: [
          {
            attributeId: ATTR_COLOR,
            attributeCode: "shell_color",
            attributeLabel: "Color",
            attributeValueId: VAL_OBSIDIAN,
            valueCode: "obsidian",
            valueLabel: "Obsidian",
          },
          {
            attributeId: ATTR_SIZE,
            attributeCode: "garment_size",
            attributeLabel: "Size",
            attributeValueId: VAL_L,
            valueCode: "l",
            valueLabel: "L",
          },
        ],
        inStock: false,
        media: [],
      },
      {
        id: VAR_SLATE_M,
        sku: "KR-MTSJ-SLATE-M",
        optionSignature: "COLOR:SLATE|SIZE:M",
        price: {
          currency: "INR",
          amountMinor: 349900,
          compareAtMinor: 399900,
          formattedPrice: "₹3,499.00",
          formattedCompareAt: "₹3,999.00",
        },
        weightG: 480,
        options: [
          {
            attributeId: ATTR_COLOR,
            attributeCode: "shell_color",
            attributeLabel: "Color",
            attributeValueId: VAL_SLATE,
            valueCode: "slate",
            valueLabel: "Slate",
          },
          {
            attributeId: ATTR_SIZE,
            attributeCode: "garment_size",
            attributeLabel: "Size",
            attributeValueId: VAL_M,
            valueCode: "m",
            valueLabel: "M",
          },
        ],
        inStock: true,
        media: [],
      },
    ],
    variantAxes: [
      {
        attributeId: ATTR_COLOR,
        attributeCode: "shell_color",
        attributeLabel: "Color",
        options: [
          { attributeValueId: VAL_OBSIDIAN, valueCode: "obsidian", valueLabel: "Obsidian" },
          { attributeValueId: VAL_SLATE, valueCode: "slate", valueLabel: "Slate" },
        ],
      },
      {
        attributeId: ATTR_SIZE,
        attributeCode: "garment_size",
        attributeLabel: "Size",
        options: [
          { attributeValueId: VAL_M, valueCode: "m", valueLabel: "M" },
          { attributeValueId: VAL_L, valueCode: "l", valueLabel: "L" },
        ],
      },
    ],
    categories: [{ id: "cat-1", slug: "outerwear", title: "Outerwear" }],
    attributes: [{ code: "fit", label: "Fit", values: ["Regular"] }],
    sizeGuide: null,
    addons: [],
    anyVariantInStock: true,
  };
}

describe("ProductDetailView 8D.3 variant selector and dynamic PDP updates", () => {
  it("switches SKU, dynamic pricing, compare-at pricing, gallery image, and OOS feedback as options change", () => {
    const product = buildInteractiveJacketProduct();
    render(
      <ProductDetailView
        product={product}
        brandName="Kitroom Apparel"
        publishedPageSlugs={["returns"]}
      />,
    );

    const shell = document.querySelector('[data-slot="product-configuration-shell"]')!;
    expect(shell).toHaveAttribute("data-configuration-status", "INCOMPLETE_SELECTION");
    expect(screen.getByText("From ₹3,299.00")).toBeInTheDocument();
    expect(screen.getByText("Select options")).toBeInTheDocument();

    const colorGroup = screen.getByRole("radiogroup", { name: "Color" });
    const sizeGroup = screen.getByRole("radiogroup", { name: "Size" });

    // Keyboard navigation inside Color radiogroup
    const obsidianRadio = within(colorGroup).getByRole("radio", { name: "Obsidian" });
    obsidianRadio.focus();
    fireEvent.keyDown(colorGroup, { key: "ArrowRight" });
    const slateRadio = within(colorGroup).getByRole("radio", { name: "Slate" });
    expect(document.activeElement).toBe(slateRadio);

    // Select Slate + M -> updates price to 3499 + compare-at 3999 + SKU + switches primary image
    fireEvent.click(slateRadio);
    fireEvent.click(within(sizeGroup).getByRole("radio", { name: "M" }));

    expect(shell).toHaveAttribute("data-configuration-status", "AVAILABLE_VARIANT");
    expect(shell).toHaveAttribute("data-resolved-sku", "KR-MTSJ-SLATE-M");
    const priceRow = document.querySelector('[data-slot="pdp-price-and-stock"]') as HTMLElement;
    expect(within(priceRow).getByText("₹3,499.00")).toBeInTheDocument();
    expect(within(priceRow).getByText("₹3,999.00")).toBeInTheDocument();
    expect(screen.getByText("SKU: KR-MTSJ-SLATE-M")).toBeInTheDocument();
    expect(screen.getByText("In stock")).toBeInTheDocument();
    expect(
      screen.getByRole("button", {
        name: /View larger image: Meridian Slate colorway studio view/i,
      }),
    ).toBeInTheDocument();

    // Switch to Obsidian + L -> recovers from incompatible pairing seamlessly and renders Out of stock
    fireEvent.click(obsidianRadio);
    fireEvent.click(within(sizeGroup).getByRole("radio", { name: /L/i }));

    expect(shell).toHaveAttribute("data-configuration-status", "UNAVAILABLE_VARIANT");
    expect(shell).toHaveAttribute("data-resolved-sku", "KR-MTSJ-L");
    expect(within(priceRow).getByText("₹3,699.00")).toBeInTheDocument();
    expect(screen.getByText("Currently out of stock")).toBeInTheDocument();

    // Selecting incompatible Slate recovers cleanly back to INCOMPLETE_SELECTION without trapping
    fireEvent.click(within(colorGroup).getByRole("radio", { name: /Slate/i }));
    expect(shell).toHaveAttribute("data-configuration-status", "INCOMPLETE_SELECTION");

    // Clear selection restores initial range pricing cleanly
    fireEvent.click(screen.getByRole("button", { name: "Clear selection" }));
    expect(screen.getByText("From ₹3,299.00")).toBeInTheDocument();
  });

  it("ignores spoofed query-string variant parameters cleanly", () => {
    const product = buildInteractiveJacketProduct();
    render(
      <ProductDetailView
        product={product}
        brandName="Kitroom Apparel"
        initialVariantIdParam="99999999-9999-4999-8999-999999999999"
        initialSkuParam="<img src=x onerror=alert(1)>"
      />,
    );

    const shell = document.querySelector('[data-slot="product-configuration-shell"]')!;
    expect(shell).toHaveAttribute("data-configuration-status", "INCOMPLETE_SELECTION");
    expect(shell).toHaveAttribute("data-resolved-variant-id", "");
  });
});
