import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { ProductDetailView } from "../components/product/ProductDetailView";
import {
  adaptProductAddons,
  buildLocalCustomizationSummary,
  mapServerViolationsToFields,
  validateCustomizationDraft,
} from "../lib/storefront/product-customization";
import type { ProductDetailModel } from "../lib/storefront/product-detail-types";
import { KITROOM_MEDIA_ID_1 } from "./fixtures/storefront-fixtures";

const ADDON_NAME = "11111111-1111-4111-8111-000000000001";
const ADDON_NUM = "11111111-1111-4111-8111-000000000002";
const ADDON_PATCH = "11111111-1111-4111-8111-000000000003";
const ADDON_TAG = "11111111-1111-4111-8111-000000000004";
const VARIANT_ID = "22222222-2222-4222-8222-000000000001";

function buildKnitTopWithAddons(): ProductDetailModel {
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
    sizeGuide: {
      unitDefault: "CM",
      measurements: {
        columns: [{ key: "chest", label: "Chest" }],
        rows: [{ label: "M", values: { chest: 100 } }],
      },
      fitNotes: "Regular fit.",
    },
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
      {
        addonId: ADDON_NUM,
        code: "print_number",
        type: "NUMBER",
        label: "Squad Number Print",
        pricePaise: 5000,
        currency: "INR",
        constraints: {
          required: false,
          minDigits: 1,
          maxDigits: 2,
        },
      },
      {
        addonId: ADDON_PATCH,
        code: "sleeve_patch",
        type: "OPTION_COMPONENT",
        label: "Woven Sleeve Patch",
        pricePaise: 9900,
        currency: "INR",
        constraints: { required: false },
        componentVariantId: "44444444-4444-4444-8444-000000000001",
        componentSku: "KR-PATCH-STD",
      },
    ],
    anyVariantInStock: true,
  };
}

describe("product customization validation, summary, and server preview fencing", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("enforces server-aligned NFC, BiDi rejection, leading-zero numbers, required fields, and minor-unit math", () => {
    const fields = adaptProductAddons([
      ...buildKnitTopWithAddons().addons,
      {
        addonId: ADDON_TAG,
        code: "bag_tag_name",
        type: "TEXT",
        label: "Luggage Tag",
        pricePaise: 0,
        currency: "INR",
        constraints: {
          required: true,
          minGraphemes: 1,
          maxGraphemes: 12,
          characterClass: "LATIN_ALPHANUMERIC_BASIC",
          uppercaseFold: false,
        },
      },
    ]);

    const invalid = validateCustomizationDraft(fields, {
      [ADDON_NAME]: "A\u202EBAD",
      [ADDON_NUM]: "123",
      [ADDON_TAG]: "   ",
    });
    expect(invalid.valid).toBe(false);
    expect(invalid.fieldErrors[ADDON_NAME]).toMatch(/BiDi|prohibited/i);
    expect(invalid.fieldErrors[ADDON_NUM]).toMatch(/digits/i);
    expect(invalid.fieldErrors[ADDON_TAG]).toMatch(/required/i);

    const valid = validateCustomizationDraft(fields, {
      [ADDON_NAME]: "  chhetri ",
      [ADDON_NUM]: "07",
      [ADDON_PATCH]: true,
      [ADDON_TAG]: "R. Verma",
    });
    expect(valid.valid).toBe(true);
    expect(valid.selections).toEqual([
      { addonId: ADDON_NAME, inputValue: "CHHETRI" },
      { addonId: ADDON_NUM, inputValue: "07" },
      { addonId: ADDON_PATCH, inputValue: "SELECTED" },
      { addonId: ADDON_TAG, inputValue: "R. Verma" },
    ]);

    const summary = buildLocalCustomizationSummary(199900, fields, valid.selections, 1);
    expect(summary.addonUnitDeltaPaise).toBe(29900);
    expect(summary.configuredUnitPricePaise).toBe(229800);

    const mapped = mapServerViolationsToFields(
      [
        {
          pointer: "/selections/1/inputValue",
          code: "INVALID_NUMBER_STRING",
          message: "Bad number.",
        },
      ],
      valid.selections,
      fields,
    );
    expect(mapped.fieldErrors[ADDON_NUM]).toBe("Bad number.");
  });

  it("preserves user input on server 422 errors and displays server-verified totals on success", async () => {
    let callCount = 0;
    vi.spyOn(globalThis, "fetch").mockImplementation(async () => {
      callCount += 1;
      if (callCount === 1) {
        return new Response(
          JSON.stringify({
            status: 422,
            code: "VALIDATION_FAILED",
            detail: "Validation rejected.",
            violations: [
              {
                pointer: "/selections/0/inputValue",
                code: "DISALLOWED_CHARACTERS",
                message: "Disallowed symbol.",
              },
            ],
          }),
          { status: 422, headers: { "Content-Type": "application/json" } },
        );
      }
      return new Response(
        JSON.stringify({
          productId: "33333333-3333-4333-8333-000000000001",
          variantId: VARIANT_ID,
          sku: "KR-ATKT-M",
          quantity: 1,
          currency: "INR",
          baseUnitPricePaise: 199900,
          addonUnitDeltaPaise: 29900,
          configuredUnitPricePaise: 229800,
          lineSubtotalPaise: 229800,
          inStock: true,
          configurationHash: "abc123def456",
          selections: [],
        }),
        { status: 200, headers: { "Content-Type": "application/json" } },
      );
    });

    render(<ProductDetailView product={buildKnitTopWithAddons()} brandName="Kitroom Apparel" />);

    const nameInput = screen.getByLabelText(/Player Name Print/i) as HTMLInputElement;
    const numInput = screen.getByLabelText(/Squad Number Print/i) as HTMLInputElement;
    const patchBox = screen.getByRole("checkbox", { name: /Woven Sleeve Patch/i });

    fireEvent.change(nameInput, { target: { value: "ROHIT" } });
    fireEvent.change(numInput, { target: { value: "07" } });
    fireEvent.click(patchBox);

    // Click manual verify to trigger mocked 422
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /Verify pricing & rules/i }));
    });
    expect(await screen.findByText("Disallowed symbol.")).toBeInTheDocument();
    // Unaffected inputs survive!
    expect(nameInput.value).toBe("ROHIT");
    expect(numInput.value).toBe("07");
    expect(patchBox).toBeChecked();

    // Retry verify -> succeeds and shows Server verified + ₹2,298.00
    await act(async () => {
      fireEvent.click(screen.getByRole("button", { name: /Verify pricing & rules/i }));
    });
    await waitFor(() => {
      expect(screen.getByText("Server verified")).toBeInTheDocument();
    });
    expect(document.querySelector('[data-slot="configured-line-total"]')?.textContent).toBe(
      "₹2,298.00",
    );
  });
});
