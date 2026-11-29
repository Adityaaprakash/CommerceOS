import { z } from "zod";

export const currencyCodeSchema = z.literal("INR");

export const minorAmountSchema = z.number().int().nonnegative().max(Number.MAX_SAFE_INTEGER);

export const minorMoneySchema = z.object({
  amountMinor: minorAmountSchema,
  currency: currencyCodeSchema,
});

const inrFormatter = new Intl.NumberFormat("en-IN", {
  style: "currency",
  currency: "INR",
  minimumFractionDigits: 2,
  maximumFractionDigits: 2,
});

export function formatInrFromMinor(amountMinor: number): string {
  const parsed = minorAmountSchema.parse(amountMinor);
  return inrFormatter.format(parsed / 100);
}
