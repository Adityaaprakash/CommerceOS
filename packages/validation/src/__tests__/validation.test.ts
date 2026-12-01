import { describe, expect, it } from "vitest";
import {
  countryCodeSchema,
  formatInrFromMinor,
  hsnCodeSchema,
  minorMoneySchema,
  productSlugSchema,
  sizeGuideMeasurementsSchema,
  sizeGuideOverrideSchema,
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
});
