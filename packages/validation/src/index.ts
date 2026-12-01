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

export const productStatusSchema = z.enum(["DRAFT", "PUBLISHED", "ARCHIVED"]);
export const productTaxClassSchema = z.enum(["STANDARD", "REDUCED", "EXEMPT", "ZERO_RATED"]);
export const measurementUnitSchema = z.enum(["CM", "IN"]);

export const productSlugSchema = z
  .string()
  .trim()
  .toLowerCase()
  .min(2)
  .max(160)
  .regex(/^[a-z0-9]+(?:-[a-z0-9]+)*$/, "Invalid canonical product slug");

export const sizeGuideCodeSchema = z
  .string()
  .trim()
  .toLowerCase()
  .min(2)
  .max(64)
  .regex(/^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$/, "Invalid size guide code");

export const hsnCodeSchema = z
  .string()
  .trim()
  .regex(/^[0-9]{4}([0-9]{2}([0-9]{2})?)?$/, "HSN code must be 4, 6, or 8 digits");

export const countryCodeSchema = z
  .string()
  .trim()
  .toUpperCase()
  .regex(/^[A-Z]{2}$/, "Country code must be ISO 3166-1 alpha-2");

export const measurementColumnSchema = z.object({
  key: z
    .string()
    .trim()
    .toLowerCase()
    .min(1)
    .max(40)
    .regex(/^[a-z0-9][a-z0-9_-]{0,39}$/),
  label: z.string().trim().min(1).max(80),
});

export const measurementRowSchema = z.object({
  label: z.string().trim().min(1).max(60),
  values: z.record(z.string(), z.number().finite().positive().max(100000)),
});

export const sizeGuideMeasurementsSchema = z
  .object({
    columns: z.array(measurementColumnSchema).min(1).max(20),
    rows: z.array(measurementRowSchema).min(1).max(50),
  })
  .superRefine((data, ctx) => {
    const keys = new Set<string>();
    for (const col of data.columns) {
      if (keys.has(col.key)) {
        ctx.addIssue({ code: "custom", message: `Duplicate column key: ${col.key}` });
      }
      keys.add(col.key);
    }
    const rowLabels = new Set<string>();
    for (const row of data.rows) {
      const normalized = row.label.trim().toLowerCase();
      if (rowLabels.has(normalized)) {
        ctx.addIssue({ code: "custom", message: `Duplicate row label: ${row.label}` });
      }
      rowLabels.add(normalized);
      for (const k of keys) {
        if (row.values[k] === undefined) {
          ctx.addIssue({ code: "custom", message: `Missing value for column: ${k}` });
        }
      }
      for (const k of Object.keys(row.values)) {
        if (!keys.has(k)) {
          ctx.addIssue({ code: "custom", message: `Unknown column key: ${k}` });
        }
      }
    }
  });

export const sizeGuideOverrideSchema = z
  .object({
    unitDefault: measurementUnitSchema.optional(),
    measurements: sizeGuideMeasurementsSchema.optional(),
    fitNotes: z.string().trim().max(1000).optional(),
  })
  .refine(
    (v) =>
      v.unitDefault !== undefined ||
      v.measurements !== undefined ||
      (v.fitNotes !== undefined && v.fitNotes.length > 0),
    { message: "Override must specify at least one section" },
  )
  .refine((v) => v.measurements === undefined || v.unitDefault !== undefined, {
    message: "Measurement unit must be specified when supplying override measurements",
  });
