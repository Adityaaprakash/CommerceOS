import { describe, expect, it } from "vitest";
import {
  countryCodeSchema,
  formatInrFromMinor,
  hsnCodeSchema,
  initiateMediaUploadSchema,
  minorMoneySchema,
  packageDimensionsSchema,
  productSlugSchema,
  sizeGuideMeasurementsSchema,
  sizeGuideOverrideSchema,
  variantPricingSchema,
  variantSkuSchema,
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
});
