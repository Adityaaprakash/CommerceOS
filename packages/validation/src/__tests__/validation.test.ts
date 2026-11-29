import { describe, expect, it } from "vitest";
import { formatInrFromMinor, minorMoneySchema } from "../index";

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
});
