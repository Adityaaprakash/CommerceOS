import { describe, expect, it } from "vitest";
import {
  addonNumberStringSchema,
  attributeFilterTokenSchema,
  categoryInputSchema,
  collectionInputSchema,
  countGraphemes,
  countryCodeSchema,
  createAddonInputSchema,
  formatInrFromMinor,
  hsnCodeSchema,
  initiateMediaUploadSchema,
  minorMoneySchema,
  normalizeAddonPrintText,
  packageDimensionsSchema,
  productSlugSchema,
  publicProductSearchParamsSchema,
  replaceProductAddonsInputSchema,
  searchSuggestionQuerySchema,
  sizeGuideMeasurementsSchema,
  sizeGuideOverrideSchema,
  themeSettingsSchema,
  variantSkuSchema,
  variantPricingSchema,
  variantWeightGSchema,
} from "../index";

describe("@commerceos/validation foundation", () => {
  it("validates integer paise and formats INR cleanly", () => {
    const parsed = minorMoneySchema.parse({ amountMinor: 129900, currency: "INR" });
    expect(parsed.amountMinor).toBe(129900);
    expect(formatInrFromMinor(parsed.amountMinor)).toContain("1,299.00");
  });

  it("rejects fractional or negative paise", () => {
    expect(() => minorMoneySchema.parse({ amountMinor: 12.5, currency: "INR" })).toThrow();
    expect(() => minorMoneySchema.parse({ amountMinor: -1, currency: "INR" })).toThrow();
  });

  it("validates domain-neutral product slugs, HSN strings with leading zeros, and ISO country codes", () => {
    expect(productSlugSchema.parse("  Canvas-Tote-26  ")).toBe("canvas-tote-26");
    expect(() => productSlugSchema.parse("bad/slug")).toThrow();
    expect(() => productSlugSchema.parse("bad--slug")).toThrow();

    expect(hsnCodeSchema.parse("01012100")).toBe("01012100");
    expect(() => hsnCodeSchema.parse("123")).toThrow();
    expect(() => hsnCodeSchema.parse("6109A0")).toThrow();

    expect(countryCodeSchema.parse(" in ")).toBe("IN");
    expect(() => countryCodeSchema.parse("IND")).toThrow();
  });

  it("validates size-guide measurements and rejects mismatched row/column structures", () => {
    const valid = sizeGuideMeasurementsSchema.parse({
      columns: [
        { key: "width", label: "Width" },
        { key: "depth", label: "Depth" },
      ],
      rows: [{ label: "Medium", values: { width: 32, depth: 12 } }],
    });
    expect(valid.columns).toHaveLength(2);

    expect(() =>
      sizeGuideMeasurementsSchema.parse({
        columns: [{ key: "width", label: "Width" }],
        rows: [{ label: "Medium", values: { unknown: 10 } }],
      }),
    ).toThrow();

    expect(() => sizeGuideOverrideSchema.parse({ fitNotes: "   " })).toThrow();
    expect(() => sizeGuideOverrideSchema.parse({ measurements: valid })).toThrow();
    expect(
      sizeGuideOverrideSchema.parse({ unitDefault: "CM", measurements: valid }).unitDefault,
    ).toBe("CM");
  });

  it("validates Phase 3B SKU, pricing, shipping weight, dimensions, and media initiation schemas", () => {
    expect(variantSkuSchema.parse("  ves-500-matte ")).toBe("VES-500-MATTE");
    expect(() => variantSkuSchema.parse("A")).toThrow();
    expect(() => variantSkuSchema.parse("bad/sku")).toThrow();

    expect(variantWeightGSchema.parse(420)).toBe(420);
    expect(() => variantWeightGSchema.parse(0)).toThrow();
    expect(() => variantWeightGSchema.parse(1_000_001)).toThrow();

    expect(
      variantPricingSchema.parse({ pricePaise: 149900, compareAtPaise: 179900, currency: "INR" })
        .pricePaise,
    ).toBe(149900);
    expect(() =>
      variantPricingSchema.parse({ pricePaise: 200000, compareAtPaise: 150000, currency: "INR" }),
    ).toThrow();

    expect(
      packageDimensionsSchema.parse({ unit: "CM", length: 10, width: 8, height: 4 }).unit,
    ).toBe("CM");
    expect(() =>
      packageDimensionsSchema.parse({ unit: "CM", length: -1, width: 8, height: 4 }),
    ).toThrow();

    const validProductId = "11111111-1111-4111-8111-111111111111";
    const upload = initiateMediaUploadSchema.parse({
      productId: validProductId,
      contentType: "image/jpeg",
      sizeBytes: 2048,
      altText: "  Product hero photo ",
    });
    expect(upload.altText).toBe("Product hero photo");
    expect(() =>
      initiateMediaUploadSchema.parse({
        productId: validProductId,
        contentType: "image/svg+xml",
        sizeBytes: 1024,
        altText: "Bad type",
      }),
    ).toThrow();
    expect(() =>
      initiateMediaUploadSchema.parse({
        productId: validProductId,
        contentType: "image/png",
        sizeBytes: 10 * 1024 * 1024 + 1,
        altText: "Too big",
      }),
    ).toThrow();
  });

  it("validates Phase 3C category, collection, search filter, and storefront theme schemas", () => {
    expect(categoryInputSchema.parse({ slug: "Home-Goods", title: "Home Goods" }).slug).toBe(
      "home-goods",
    );
    expect(
      collectionInputSchema.parse({ slug: "seasonal-edit", title: "Seasonal Edit" }).slug,
    ).toBe("seasonal-edit");
    expect(attributeFilterTokenSchema.parse("size:s,m")).toBe("size:s,m");
    expect(() => attributeFilterTokenSchema.parse("size:")).toThrow();

    const parsedSearch = publicProductSearchParamsSchema.parse({
      q: "linen",
      attr: ["fabric:cotton"],
      minPrice: 10000,
      maxPrice: 50000,
      sort: "PRICE_ASC",
      limit: 20,
    });
    expect(parsedSearch.sort).toBe("PRICE_ASC");
    expect(() =>
      publicProductSearchParamsSchema.parse({ minPrice: 50000, maxPrice: 10000 }),
    ).toThrow();

    expect(searchSuggestionQuerySchema.parse({ q: "  cup  " }).q).toBe("cup");
    expect(() => searchSuggestionQuerySchema.parse({ q: "a" })).toThrow();

    expect(
      themeSettingsSchema.parse({
        brandName: "Nordic Craft",
        accentColor: "#171717",
        onAccentColor: "#FFFFFF",
        fontPreset: "GEIST",
        layoutPreset: "EDITORIAL",
        navigation: [{ label: "Shop", href: "/products" }],
        footer: { tagline: "Demo", showPolicyLinks: true },
      }).fontPreset,
    ).toBe("GEIST");
    expect(() =>
      themeSettingsSchema.parse({
        brandName: "Brand",
        accentColor: "#171717",
        onAccentColor: "#FFFFFF",
        fontPreset: "GEIST",
        layoutPreset: "EDITORIAL",
        navigation: [{ label: "Phish", href: "//evil.example" }],
        footer: { tagline: "Demo", showPolicyLinks: true },
      }),
    ).toThrow();
  });

  it("validates Phase 3D add-on schemas, NFC grapheme parity, BiDi rejection, and leading-zero number strings", () => {
    expect(addonNumberStringSchema.parse("00")).toBe("00");
    expect(addonNumberStringSchema.parse("07")).toBe("07");
    expect(addonNumberStringSchema.parse("10")).toBe("10");
    expect(() => addonNumberStringSchema.parse(7 as unknown)).toThrow();
    expect(() => addonNumberStringSchema.parse("100")).toThrow();
    expect(() => addonNumberStringSchema.parse(" 7")).toThrow();

    expect(countGraphemes("A".repeat(19) + "e\u0301")).toBe(20);
    expect(normalizeAddonPrintText("  J. DOE-07  ")).toBe("J. DOE-07");
    expect(normalizeAddonPrintText("Virat 18", 20, "PRINT_LATIN_UPPER_DIGITS", true)).toBe(
      "VIRAT 18",
    );
    expect(
      normalizeAddonPrintText("Jos\u0065\u0301", 20, "UNICODE_LETTERS_MARKS_DIGITS_BASIC"),
    ).toBe("Jos\u00E9");
    expect(() => normalizeAddonPrintText("AB\u202ECD")).toThrow();
    expect(() => normalizeAddonPrintText("\u3000AB")).toThrow();
    expect(() => normalizeAddonPrintText("AB\u00ADCD")).toThrow();
    expect(() => normalizeAddonPrintText("AB\u2060CD")).toThrow();
    expect(() => normalizeAddonPrintText("A", 20, "PRINT_LATIN_UPPER_DIGITS", false, 2)).toThrow();
    expect(() => normalizeAddonPrintText("A".repeat(21))).toThrow();

    expect(
      createAddonInputSchema.parse({
        code: "Print_Name",
        type: "TEXT",
        label: "Print Name",
        pricePaise: 15000,
      }).code,
    ).toBe("print_name");
    expect(
      replaceProductAddonsInputSchema.parse({
        bindings: [
          { addonId: "11111111-1111-4111-8111-111111111111", constraints: { required: false } },
        ],
      }).bindings,
    ).toHaveLength(1);
  });
});
