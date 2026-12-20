import { describe, expect, it } from "vitest";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";
import {
  clearVariantSelections,
  resolveInitialVariantSelections,
  resolveVariantSelectionState,
  selectVariantOption,
} from "../lib/storefront/variant-selection";

const ATTR_COLOR = "11111111-1111-4111-8111-111111111111";
const ATTR_SIZE = "22222222-2222-4222-8222-222222222222";
const VAL_OBSIDIAN = "aaaa1111-1111-4111-8111-111111111111";
const VAL_SLATE = "aaaa2222-2222-4222-8222-222222222222";
const VAL_M = "bbbb1111-1111-4111-8111-111111111111";
const VAL_L = "bbbb2222-2222-4222-8222-222222222222";

const IMG_GENERAL_1 = "99990001-1111-4111-8111-111111111111";
const IMG_VAR_OBSIDIAN_M = "99990002-1111-4111-8111-111111111111";
const IMG_VAR_SLATE_M = "99990003-1111-4111-8111-111111111111";

const VAR_OBSIDIAN_M = "33330001-1111-4111-8111-111111111111";
const VAR_OBSIDIAN_L = "33330002-1111-4111-8111-111111111111";
const VAR_SLATE_M = "33330003-1111-4111-8111-111111111111";

function buildMultiAxisJacketFixture(): ProductDetailModel {
  return {
    id: "77770001-1111-4111-8111-111111111111",
    slug: "meridian-track-shell-jacket",
    href: "/products/meridian-track-shell-jacket",
    title: "Meridian Track Shell Jacket",
    description: "Technical track jacket",
    descriptionDocument: { blocks: [], truncated: false },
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
        mediaId: IMG_GENERAL_1,
        variantId: null,
        src: `/api/v1/storefront/media/${IMG_GENERAL_1}`,
        alt: "Shell Jacket general view",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 0,
      },
      {
        mediaId: IMG_VAR_OBSIDIAN_M,
        variantId: VAR_OBSIDIAN_M,
        src: `/api/v1/storefront/media/${IMG_VAR_OBSIDIAN_M}`,
        alt: "Obsidian M cuff detail",
        width: 640,
        height: 800,
        contentType: "image/jpeg",
        sortOrder: 1,
      },
      {
        mediaId: IMG_VAR_SLATE_M,
        variantId: VAR_SLATE_M,
        src: `/api/v1/storefront/media/${IMG_VAR_SLATE_M}`,
        alt: "Slate studio view",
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
    categories: [],
    attributes: [],
    sizeGuide: null,
    addons: [],
    anyVariantInStock: true,
  };
}

describe("variant-selection domain state machine", () => {
  it("Case A: single-variant product auto-resolves without selection prompts", () => {
    const base = buildMultiAxisJacketFixture();
    const singleProduct: ProductDetailModel = {
      ...base,
      variants: [{ ...base.variants[0]!, options: [], optionSignature: "SIZE:M" }],
      variantAxes: [],
    };

    const initial = resolveInitialVariantSelections(singleProduct);
    const state = resolveVariantSelectionState(singleProduct, initial);

    expect(state.status).toBe("AVAILABLE_VARIANT");
    expect(state.isSingleVariantAutoResolved).toBe(true);
    expect(state.resolvedVariant?.sku).toBe("KR-MTSJ-M");
    expect(state.purchaseBoundary.valid).toBe(true);
    expect(state.purchaseBoundary.inStock).toBe(true);
  });

  it("Case C/D/E/F: multi-axis incomplete selection requires choice, resolves variant pricing, OOS, and variant media", () => {
    const product = buildMultiAxisJacketFixture();

    const empty = resolveVariantSelectionState(product, {});
    expect(empty.status).toBe("INCOMPLETE_SELECTION");
    expect(empty.availabilityState).toBe("SELECTION_REQUIRED");
    expect(empty.resolvedVariant).toBeNull();
    expect(empty.missingAxes.map((a) => a.attributeLabel)).toEqual(["Color", "Size"]);
    expect(empty.galleryImages[0]?.mediaId).toBe(IMG_GENERAL_1);

    // Pick Obsidian -> incomplete, both M and L compatible, L marked out-of-stock candidate
    const afterObsidian = selectVariantOption(product, {}, ATTR_COLOR, VAL_OBSIDIAN);
    const obsidianState = resolveVariantSelectionState(product, afterObsidian);
    expect(obsidianState.status).toBe("INCOMPLETE_SELECTION");
    expect(obsidianState.missingAxes.map((a) => a.attributeCode)).toEqual(["garment_size"]);

    // Pick L -> KR-MTSJ-L (out of stock, 369900 paise, avoids Slate media)
    const obsidianL = selectVariantOption(product, afterObsidian, ATTR_SIZE, VAL_L);
    const obsidianLState = resolveVariantSelectionState(product, obsidianL);
    expect(obsidianLState.status).toBe("UNAVAILABLE_VARIANT");
    expect(obsidianLState.resolvedVariant?.sku).toBe("KR-MTSJ-L");
    expect(obsidianLState.displayPrice?.amountMinor).toBe(369900);
    expect(obsidianLState.availabilityState).toBe("OUT_OF_STOCK");
    expect(obsidianLState.galleryImages.map((g) => g.mediaId)).toEqual([IMG_GENERAL_1]);

    // Slate value should report incompatible while L is active, and clicking Slate drops L cleanly
    const colorAxis = obsidianLState.axisStates.find((a) => a.attributeCode === "shell_color")!;
    const slateOpt = colorAxis.options.find((o) => o.valueCode === "slate")!;
    expect(slateOpt.compatibleWithCurrentSelection).toBe(false);
    expect(slateOpt.existsInProduct).toBe(true);

    const switchedToSlate = selectVariantOption(product, obsidianL, ATTR_COLOR, VAL_SLATE);
    expect(switchedToSlate).toEqual({ [ATTR_COLOR]: VAL_SLATE });
    const slatePartialState = resolveVariantSelectionState(product, switchedToSlate);
    expect(slatePartialState.galleryImages[0]?.mediaId).toBe(IMG_VAR_SLATE_M);

    const slateM = selectVariantOption(product, switchedToSlate, ATTR_SIZE, VAL_M);
    const slateMState = resolveVariantSelectionState(product, slateM);
    expect(slateMState.status).toBe("AVAILABLE_VARIANT");
    expect(slateMState.resolvedVariant?.sku).toBe("KR-MTSJ-SLATE-M");
    expect(slateMState.displayPrice?.amountMinor).toBe(349900);
    expect(slateMState.displayPrice?.compareAtMinor).toBe(399900);
    expect(slateMState.galleryImages[0]?.mediaId).toBe(IMG_VAR_SLATE_M);
    expect(slateMState.galleryImages.some((g) => g.mediaId === IMG_VAR_OBSIDIAN_M)).toBe(false);
  });

  it("models INVALID_COMBINATION if nonexistent multi-axis tuple is supplied directly and allows clear reset", () => {
    const product = buildMultiAxisJacketFixture();
    const invalidState = resolveVariantSelectionState(product, {
      [ATTR_COLOR]: VAL_SLATE,
      [ATTR_SIZE]: VAL_L,
    });
    expect(invalidState.status).toBe("INVALID_COMBINATION");
    expect(invalidState.resolvedVariant).toBeNull();
    expect(invalidState.purchaseBoundary.completeness).toBe("INVALID");
    expect(invalidState.purchaseBoundary.valid).toBe(false);

    const cleared = clearVariantSelections();
    expect(resolveVariantSelectionState(product, cleared).status).toBe("INCOMPLETE_SELECTION");
  });

  it("rejects spoofed/foreign variant IDs and SKUs in URL initialization while honoring valid product SKUs", () => {
    const product = buildMultiAxisJacketFixture();

    expect(
      resolveInitialVariantSelections(product, {
        variantId: "99999999-9999-4999-8999-999999999999",
        sku: "OTHER-TENANT-SKU",
      }),
    ).toEqual({});

    expect(
      resolveInitialVariantSelections(product, {
        sku: "<script>alert(1)</script>",
      }),
    ).toEqual({});

    expect(
      resolveInitialVariantSelections(product, {
        sku: "kr-mtsj-slate-m",
      }),
    ).toEqual({
      [ATTR_COLOR]: VAL_SLATE,
      [ATTR_SIZE]: VAL_M,
    });
  });
});
