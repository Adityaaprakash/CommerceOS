import { z } from "zod";

// Disable Zod v4 eval/Function JIT compilation so strict production CSP (`script-src` without `unsafe-eval`) runs with zero violations.
z.config({ jitless: true });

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

export const MAX_SAFE_PAISE = Number.MAX_SAFE_INTEGER;
export const MAX_VARIANT_WEIGHT_G = 1_000_000;
export const MAX_MEDIA_UPLOAD_BYTES = 10 * 1024 * 1024;
export const ALLOWED_MEDIA_CONTENT_TYPES = ["image/jpeg", "image/png"] as const;

export const attributeTypeSchema = z.enum(["SELECT", "TEXT", "NUMBER", "BOOLEAN"]);
export const dimensionUnitSchema = z.enum(["MM", "CM", "IN"]);
export const productImageStatusSchema = z.enum([
  "UPLOADING",
  "QUARANTINED",
  "SCANNING",
  "PUBLISHED",
  "REJECTED",
]);

export const variantSkuSchema = z
  .string()
  .trim()
  .toUpperCase()
  .min(2)
  .max(64)
  .regex(
    /^[A-Z0-9](?:[A-Z0-9._-]{0,62}[A-Z0-9])$/,
    "SKU must contain uppercase ASCII letters, digits, '.', '-', or '_'",
  );

export const attributeCodeSchema = z
  .string()
  .trim()
  .toLowerCase()
  .min(1)
  .max(64)
  .regex(
    /^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?$/,
    "Code must use lowercase ASCII letters, digits, '-' or '_'",
  );

export const variantWeightGSchema = z.number().int().min(1).max(MAX_VARIANT_WEIGHT_G);

export const packageDimensionsSchema = z.object({
  unit: dimensionUnitSchema,
  length: z.number().finite().positive().max(10000),
  width: z.number().finite().positive().max(10000),
  height: z.number().finite().positive().max(10000),
});

export const variantPricingSchema = z
  .object({
    pricePaise: minorAmountSchema,
    compareAtPaise: minorAmountSchema.nullish(),
    currency: currencyCodeSchema.default("INR"),
  })
  .refine((v) => v.compareAtPaise == null || v.compareAtPaise >= v.pricePaise, {
    message: "Compare-at price must be greater than or equal to price",
  });

export const mediaContentTypeSchema = z.enum(ALLOWED_MEDIA_CONTENT_TYPES);
export const mediaExpectedSizeSchema = z.number().int().min(1).max(MAX_MEDIA_UPLOAD_BYTES);
export const mediaAltTextSchema = z.string().trim().min(1).max(300);

export const initiateMediaUploadSchema = z.object({
  productId: z.string().uuid(),
  variantId: z.string().uuid().optional(),
  contentType: mediaContentTypeSchema,
  sizeBytes: mediaExpectedSizeSchema,
  altText: mediaAltTextSchema,
  sortOrder: z.number().int().min(0).optional(),
});

export const catalogSortModeSchema = z.enum(["NEWEST", "RELEVANCE", "PRICE_ASC", "PRICE_DESC"]);

export const categoryInputSchema = z.object({
  parentId: z.string().uuid().nullish(),
  slug: productSlugSchema,
  title: z.string().trim().min(1).max(160),
  sortOrder: z.number().int().min(0).default(0),
  active: z.boolean().default(true),
});

export const collectionInputSchema = z.object({
  slug: productSlugSchema,
  title: z.string().trim().min(1).max(200),
  description: z.string().trim().max(2000).nullish(),
});

export const attributeFilterTokenSchema = z
  .string()
  .trim()
  .regex(
    /^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?:[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?(?:,[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])?)*$/,
    "Filter must follow 'attr_code:val1,val2' format",
  );

export const publicProductSearchParamsSchema = z
  .object({
    q: z.string().trim().max(120).optional(),
    category: productSlugSchema.optional(),
    collection: productSlugSchema.optional(),
    attr: z.array(attributeFilterTokenSchema).max(10).optional(),
    minPrice: minorAmountSchema.optional(),
    maxPrice: minorAmountSchema.optional(),
    sort: catalogSortModeSchema.optional(),
    cursor: z.string().trim().min(1).max(512).optional(),
    limit: z.number().int().min(1).max(50).optional(),
  })
  .refine((v) => v.minPrice === undefined || v.maxPrice === undefined || v.maxPrice >= v.minPrice, {
    message: "maxPrice must be greater than or equal to minPrice",
  });

export const searchSuggestionQuerySchema = z.object({
  q: z.string().trim().min(2).max(80),
  limit: z.number().int().min(1).max(20).optional(),
});

export const storefrontSectionTypeSchema = z.enum([
  "ANNOUNCEMENT",
  "HERO",
  "FEATURED_COLLECTIONS",
  "NEW_ARRIVALS",
  "TRUST_POLICY_STRIP",
  "FOOTER",
]);

export const themePresetCodeSchema = z.enum(["EDITORIAL_DEFAULT", "MINIMAL_GRID", "WARM_CRAFT"]);
export const hexColorSchema = z
  .string()
  .trim()
  .regex(/^#[0-9A-Fa-f]{6}$/);
export const safeRelativePathSchema = z
  .string()
  .trim()
  .min(1)
  .max(240)
  .refine((v) => v.startsWith("/") && !v.startsWith("//"), "Href must be a safe relative path");

export const themeSettingsSchema = z.object({
  brandName: z.string().trim().min(1).max(120),
  accentColor: hexColorSchema,
  onAccentColor: hexColorSchema,
  fontPreset: z.enum(["GEIST", "INTER", "SYSTEM"]),
  layoutPreset: z.enum(["EDITORIAL", "COMPACT_GRID", "SHOWCASE"]),
  navigation: z
    .array(
      z.object({
        label: z.string().trim().min(1).max(40),
        href: safeRelativePathSchema,
      }),
    )
    .max(8),
  footer: z.object({
    tagline: z.string().trim().max(160),
    showPolicyLinks: z.boolean(),
  }),
});

export const MAX_ADDON_TEXT_GRAPHEMES = 20;
export const MAX_ADDON_RAW_UTF16_UNITS = 160;
export const MAX_ADDONS_PER_PRODUCT = 20;

export const addonTypeSchema = z.enum(["TEXT", "NUMBER", "OPTION_COMPONENT"]);
export const textCharacterClassSchema = z.enum([
  "PRINT_LATIN_UPPER_DIGITS",
  "LATIN_ALPHANUMERIC_BASIC",
  "UNICODE_LETTERS_MARKS_DIGITS_BASIC",
]);

const graphemeSegmenter = new Intl.Segmenter("und", { granularity: "grapheme" });

const FORMAT_CHAR_REGEX = /\p{Cf}/u;
const SPACE_SEPARATOR_REGEX = /\p{Zs}/u;

function hasProhibitedAddonTextChars(text: string): boolean {
  for (let i = 0; i < text.length; ) {
    const code = text.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = text.charCodeAt(i + 1);
      if (Number.isNaN(next) || next < 0xdc00 || next > 0xdfff) {
        return true;
      }
      const cp = text.codePointAt(i)!;
      const ch = String.fromCodePoint(cp);
      if (FORMAT_CHAR_REGEX.test(ch) || SPACE_SEPARATOR_REGEX.test(ch)) {
        return true;
      }
      i += 2;
      continue;
    }
    if (code >= 0xdc00 && code <= 0xdfff) {
      return true;
    }
    i += 1;
    if (code <= 0x1f || (code >= 0x7f && code <= 0x9f)) {
      return true;
    }
    const ch = String.fromCodePoint(code);
    if (FORMAT_CHAR_REGEX.test(ch) || (SPACE_SEPARATOR_REGEX.test(ch) && code !== 0x20)) {
      return true;
    }
  }
  return false;
}

function foldAsciiLowercase(text: string): string {
  let out = "";
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    if (code >= 0x61 && code <= 0x7a) {
      out += String.fromCharCode(code - 0x20);
    } else {
      out += text[i];
    }
  }
  return out;
}

export function countGraphemes(text: string): number {
  let count = 0;
  for (const _seg of graphemeSegmenter.segment(text)) {
    void _seg;
    count++;
  }
  return count;
}

export function normalizeAddonPrintText(
  raw: string,
  maxGraphemes = MAX_ADDON_TEXT_GRAPHEMES,
  characterClass: z.infer<typeof textCharacterClassSchema> = "PRINT_LATIN_UPPER_DIGITS",
  uppercaseFold = false,
  minGraphemes = 1,
): string {
  if (raw.length > MAX_ADDON_RAW_UTF16_UNITS) {
    throw new Error(`Input exceeds ${MAX_ADDON_RAW_UTF16_UNITS} UTF-16 code units`);
  }
  if (hasProhibitedAddonTextChars(raw)) {
    throw new Error("Input contains prohibited control, BiDi, or formatting characters");
  }
  const nfc = raw.trim().normalize("NFC");
  if (!nfc || hasProhibitedAddonTextChars(nfc)) {
    throw new Error("Input is blank or contains prohibited characters");
  }
  const canonical =
    uppercaseFold && characterClass === "PRINT_LATIN_UPPER_DIGITS" ? foldAsciiLowercase(nfc) : nfc;
  const effectiveMax = Math.min(maxGraphemes, MAX_ADDON_TEXT_GRAPHEMES);
  const effectiveMin = Math.min(Math.max(1, minGraphemes), effectiveMax);
  const graphemes = countGraphemes(canonical);
  if (graphemes < effectiveMin || graphemes > effectiveMax) {
    throw new Error(`Input grapheme length (${graphemes}) is outside allowed bounds`);
  }
  if (characterClass === "PRINT_LATIN_UPPER_DIGITS" && !/^[A-Z0-9 .-]+$/.test(canonical)) {
    throw new Error("Input contains characters outside PRINT_LATIN_UPPER_DIGITS");
  }
  if (characterClass === "LATIN_ALPHANUMERIC_BASIC" && !/^[A-Za-z0-9 .'-]+$/.test(canonical)) {
    throw new Error("Input contains characters outside LATIN_ALPHANUMERIC_BASIC");
  }
  if (
    characterClass === "UNICODE_LETTERS_MARKS_DIGITS_BASIC" &&
    !/^[\p{L}\p{M}0-9 .-]+$/u.test(canonical)
  ) {
    throw new Error("Input contains characters outside UNICODE_LETTERS_MARKS_DIGITS_BASIC");
  }
  return canonical;
}

/** Strict numeric string validation (never z.coerce.number(); preserves "00", "07", "10"). */
export const addonNumberStringSchema = z
  .string()
  .regex(/^[0-9]{1,2}$/, "Number add-on must be a 1-2 digit string matching ^[0-9]{1,2}$");

export const addonCodeSchema = z
  .string()
  .trim()
  .toLowerCase()
  .min(2)
  .max(64)
  .regex(/^[a-z0-9](?:[a-z0-9_-]{0,62}[a-z0-9])$/, "Invalid add-on code");

export const addonValidationSchemaInputSchema = z
  .object({
    minGraphemes: z.number().int().min(1).max(MAX_ADDON_TEXT_GRAPHEMES).optional(),
    maxGraphemes: z.number().int().min(1).max(MAX_ADDON_TEXT_GRAPHEMES).optional(),
    characterClass: textCharacterClassSchema.optional(),
    uppercaseFold: z.boolean().optional(),
    minDigits: z.number().int().min(1).max(2).optional(),
    maxDigits: z.number().int().min(1).max(2).optional(),
  })
  .strict();

export const createAddonInputSchema = z.object({
  code: addonCodeSchema,
  type: addonTypeSchema,
  label: z.string().trim().min(1).max(120),
  pricePaise: minorAmountSchema,
  currency: currencyCodeSchema.default("INR"),
  validationSchema: addonValidationSchemaInputSchema.optional(),
  componentVariantId: z.string().uuid().optional(),
  active: z.boolean().default(true),
});

export const productAddonConstraintsInputSchema = z
  .object({
    required: z.boolean().optional(),
    maxGraphemesOverride: z.number().int().min(1).max(MAX_ADDON_TEXT_GRAPHEMES).optional(),
    characterClassOverride: textCharacterClassSchema.optional(),
    minDigitsOverride: z.number().int().min(1).max(2).optional(),
    maxDigitsOverride: z.number().int().min(1).max(2).optional(),
  })
  .strict();

export const replaceProductAddonsInputSchema = z.object({
  bindings: z
    .array(
      z.object({
        addonId: z.string().uuid(),
        constraints: productAddonConstraintsInputSchema.optional(),
      }),
    )
    .max(MAX_ADDONS_PER_PRODUCT),
});
