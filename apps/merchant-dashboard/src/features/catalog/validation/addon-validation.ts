import type {
  AddonDefinitionResponse,
  AddonValidationSchemaDto,
  ProductAddonBindingResponse,
  ProductAddonConstraintsDto,
} from "@commerceos/api-client";
import {
  addonCodeSchema,
  addonNumberStringSchema,
  countGraphemes,
  MAX_ADDON_TEXT_GRAPHEMES,
  MAX_ADDONS_PER_PRODUCT,
  normalizeAddonPrintText,
} from "@commerceos/validation";
import { isMerchantApiError } from "../../../lib/api/errors";

export type CatalogAddonType = NonNullable<AddonDefinitionResponse["type"]>;
export type AddonTextCharacterClass = NonNullable<AddonValidationSchemaDto["characterClass"]>;

export const MAX_ADDON_LABEL_LENGTH = 120;
export const MAX_SAFE_PAISE_BIGINT = BigInt(Number.MAX_SAFE_INTEGER);
export { MAX_ADDON_TEXT_GRAPHEMES, MAX_ADDONS_PER_PRODUCT, countGraphemes };

export const ADDON_TYPE_OPTIONS: readonly {
  readonly value: CatalogAddonType;
  readonly label: string;
  readonly description: string;
}[] = [
  {
    value: "TEXT",
    label: "Text personalization",
    description: "Names, monograms, notes, or custom labels (1–20 graphemes, Unicode NFC).",
  },
  {
    value: "NUMBER",
    label: "Numeric code",
    description: '1–2 ASCII digits preserving exact string semantics (e.g., "00", "07", "10").',
  },
  {
    value: "OPTION_COMPONENT",
    label: "Stock-backed option",
    description: "Add-on choice linked to a separate active SKU variant in this workspace.",
  },
];

export const TEXT_CHARACTER_CLASS_OPTIONS: readonly {
  readonly value: AddonTextCharacterClass;
  readonly label: string;
  readonly rank: number;
  readonly hint: string;
}[] = [
  {
    value: "PRINT_LATIN_UPPER_DIGITS",
    label: "Uppercase Latin & digits",
    rank: 0,
    hint: "A–Z, 0–9, space, '.', '-'",
  },
  {
    value: "LATIN_ALPHANUMERIC_BASIC",
    label: "Basic Latin alphanumeric",
    rank: 1,
    hint: "A–Z, a–z, 0–9, space, '.', '-', apostrophe",
  },
  {
    value: "UNICODE_LETTERS_MARKS_DIGITS_BASIC",
    label: "Unicode letters, marks & digits",
    rank: 2,
    hint: "All Unicode letters/combining marks, 0–9, space, '.', '-'",
  },
];

export function formatAddonTypeLabel(type: CatalogAddonType | undefined): string {
  switch (type) {
    case "TEXT":
      return "Text";
    case "NUMBER":
      return "Number";
    case "OPTION_COMPONENT":
      return "Component option";
    default:
      return "Unknown";
  }
}

export function getCharacterClassMeta(value: AddonTextCharacterClass | undefined) {
  return (
    TEXT_CHARACTER_CLASS_OPTIONS.find((opt) => opt.value === value) ??
    TEXT_CHARACTER_CLASS_OPTIONS[0]!
  );
}

export function getAllowedCharacterClassOverrides(
  definitionClass: AddonTextCharacterClass | undefined,
): readonly (typeof TEXT_CHARACTER_CLASS_OPTIONS)[number][] {
  const parentRank = getCharacterClassMeta(definitionClass).rank;
  return TEXT_CHARACTER_CLASS_OPTIONS.filter((opt) => opt.rank <= parentRank);
}

export function isValidAddonCode(raw: string): boolean {
  return addonCodeSchema.safeParse(raw).success;
}

export function isEntitlementBlockedError(error: unknown): boolean {
  if (!isMerchantApiError(error)) return false;
  const code = error.code?.toUpperCase() ?? "";
  const detail = error.detail.toLowerCase();
  return (
    code === "TENANT_RESTRICTED" ||
    code === "PLAN_LIMIT_REACHED" ||
    code === "PLAN_UPGRADE_REQUIRED" ||
    ((error.status === 403 || error.status === 409) &&
      (detail.includes("entitlement") || detail.includes("limit") || detail.includes("restricted")))
  );
}

export interface EffectiveTextSchema {
  readonly minGraphemes: number;
  readonly maxGraphemes: number;
  readonly characterClass: AddonTextCharacterClass;
  readonly uppercaseFold: boolean;
}

export interface EffectiveNumberSchema {
  readonly minDigits: number;
  readonly maxDigits: number;
}

/**
 * Computes the strict intersection of definition policy and product binding override,
 * matching `AddonInputPolicy.resolveEffectiveTextSchema`.
 */
export function resolveEffectiveTextSchema(
  definitionSchema: AddonValidationSchemaDto | undefined,
  constraints: ProductAddonConstraintsDto | undefined,
): EffectiveTextSchema {
  const baseMin = Math.min(
    Math.max(definitionSchema?.minGraphemes ?? 1, 1),
    MAX_ADDON_TEXT_GRAPHEMES,
  );
  const baseMax = Math.min(
    Math.max(definitionSchema?.maxGraphemes ?? MAX_ADDON_TEXT_GRAPHEMES, baseMin),
    MAX_ADDON_TEXT_GRAPHEMES,
  );
  const baseClass: AddonTextCharacterClass =
    definitionSchema?.characterClass ?? "PRINT_LATIN_UPPER_DIGITS";
  const uppercaseFold = Boolean(definitionSchema?.uppercaseFold);

  const overrideMax = constraints?.maxGraphemesOverride;
  const effectiveMax =
    typeof overrideMax === "number" ? Math.min(baseMax, Math.max(1, overrideMax)) : baseMax;
  const effectiveMin = Math.min(baseMin, effectiveMax);

  const overrideClass = constraints?.characterClassOverride;
  const effectiveClass =
    overrideClass &&
    getCharacterClassMeta(overrideClass).rank <= getCharacterClassMeta(baseClass).rank
      ? overrideClass
      : baseClass;

  return {
    minGraphemes: effectiveMin,
    maxGraphemes: effectiveMax,
    characterClass: effectiveClass,
    uppercaseFold,
  };
}

/**
 * Computes the strict intersection of NUMBER digit bounds,
 * matching `AddonInputPolicy.resolveEffectiveNumberSchema`.
 */
export function resolveEffectiveNumberSchema(
  definitionSchema: AddonValidationSchemaDto | undefined,
  constraints: ProductAddonConstraintsDto | undefined,
): EffectiveNumberSchema {
  const baseMin = Math.min(Math.max(definitionSchema?.minDigits ?? 1, 1), 2);
  const baseMax = Math.min(Math.max(definitionSchema?.maxDigits ?? 2, baseMin), 2);

  const overrideMin = constraints?.minDigitsOverride;
  const effectiveMin =
    typeof overrideMin === "number" ? Math.max(baseMin, Math.min(overrideMin, baseMax)) : baseMin;
  const overrideMax = constraints?.maxDigitsOverride;
  const effectiveMax =
    typeof overrideMax === "number"
      ? Math.max(effectiveMin, Math.min(baseMax, overrideMax))
      : baseMax;

  return { minDigits: effectiveMin, maxDigits: effectiveMax };
}

export function validateBindingConstraintOverrides(
  definition: AddonDefinitionResponse,
  constraints: ProductAddonConstraintsDto,
): string | null {
  const type = definition.type;
  const schema = definition.validationSchema;

  if (type === "TEXT") {
    const baseMin = schema?.minGraphemes ?? 1;
    const baseMax = schema?.maxGraphemes ?? MAX_ADDON_TEXT_GRAPHEMES;
    if (constraints.maxGraphemesOverride !== undefined) {
      if (
        !Number.isInteger(constraints.maxGraphemesOverride) ||
        constraints.maxGraphemesOverride < baseMin ||
        constraints.maxGraphemesOverride > baseMax
      ) {
        return `Max graphemes override for "${definition.label}" must be between ${baseMin} and ${baseMax}.`;
      }
    }
    if (constraints.characterClassOverride !== undefined) {
      const parentRank = getCharacterClassMeta(schema?.characterClass).rank;
      const overrideRank = getCharacterClassMeta(constraints.characterClassOverride).rank;
      if (overrideRank > parentRank) {
        return `Character class override for "${definition.label}" cannot be broader than the definition policy.`;
      }
    }
    return null;
  }

  if (type === "NUMBER") {
    const baseMin = schema?.minDigits ?? 1;
    const baseMax = schema?.maxDigits ?? 2;
    const effMin = constraints.minDigitsOverride ?? baseMin;
    const effMax = constraints.maxDigitsOverride ?? baseMax;
    if (
      constraints.minDigitsOverride !== undefined &&
      (!Number.isInteger(effMin) || effMin < baseMin || effMin > baseMax)
    ) {
      return `Min digits override for "${definition.label}" must be between ${baseMin} and ${baseMax}.`;
    }
    if (
      constraints.maxDigitsOverride !== undefined &&
      (!Number.isInteger(effMax) || effMax < effMin || effMax > baseMax)
    ) {
      return `Max digits override for "${definition.label}" must be between ${effMin} and ${baseMax}.`;
    }
    return null;
  }

  return null;
}

export type PreviewValidationResult =
  | { readonly ok: true; readonly normalized: string }
  | { readonly ok: false; readonly error: string };

/**
 * Advisory client-side text preview validator delegating directly to `@commerceos/validation`
 * (NFC normalization, grapheme cluster bounds, BiDi/control/Cf rejection, closed character class).
 */
export function validatePreviewTextValue(
  raw: string,
  schema: EffectiveTextSchema,
): PreviewValidationResult {
  try {
    const normalized = normalizeAddonPrintText(
      raw,
      schema.maxGraphemes,
      schema.characterClass,
      schema.uppercaseFold,
      schema.minGraphemes,
    );
    return { ok: true, normalized };
  } catch (err) {
    return {
      ok: false,
      error: err instanceof Error ? err.message : "Value does not satisfy text policy.",
    };
  }
}

/**
 * Advisory client-side number string validator preserving exact leading-zero strings ("07").
 */
export function validatePreviewNumberValue(
  raw: string,
  schema: EffectiveNumberSchema,
): PreviewValidationResult {
  if (!addonNumberStringSchema.safeParse(raw).success) {
    return {
      ok: false,
      error: "Enter 1–2 ASCII digits only (leading zeros preserved, no spaces or decimals).",
    };
  }
  if (raw.length < schema.minDigits || raw.length > schema.maxDigits) {
    return {
      ok: false,
      error: `Enter between ${schema.minDigits} and ${schema.maxDigits} digit(s).`,
    };
  }
  return { ok: true, normalized: raw };
}

export interface PreviewPricingSummary {
  readonly basePricePaise: number;
  readonly mandatoryTotalPaise: number;
  readonly optionalSelectedTotalPaise: number;
  readonly configuredTotalPaise: number;
  readonly overflowed: boolean;
}

/**
 * Computes an informational breakdown distinguishing base variant, mandatory add-ons, and
 * selected optional add-ons using checked BigInt addition. Never counts optional add-ons as
 * mandatory and never replaces authoritative backend cart/checkout pricing.
 */
export function calculatePreviewPricing(
  basePricePaise: number,
  bindings: readonly ProductAddonBindingResponse[],
  selectedOptionalAddonIds: ReadonlySet<string>,
): PreviewPricingSummary {
  const baseBig =
    Number.isSafeInteger(basePricePaise) && basePricePaise >= 0 ? BigInt(basePricePaise) : 0n;
  let mandatoryBig = 0n;
  let optionalBig = 0n;

  for (const binding of bindings) {
    if (!binding.active || !binding.addonId) continue;
    const price =
      typeof binding.pricePaise === "number" &&
      Number.isSafeInteger(binding.pricePaise) &&
      binding.pricePaise >= 0
        ? BigInt(binding.pricePaise)
        : 0n;
    if (binding.constraints?.required) {
      mandatoryBig += price;
    } else if (selectedOptionalAddonIds.has(binding.addonId)) {
      optionalBig += price;
    }
  }

  const totalBig = baseBig + mandatoryBig + optionalBig;
  if (
    mandatoryBig > MAX_SAFE_PAISE_BIGINT ||
    optionalBig > MAX_SAFE_PAISE_BIGINT ||
    totalBig > MAX_SAFE_PAISE_BIGINT
  ) {
    return {
      basePricePaise: Number(baseBig),
      mandatoryTotalPaise: 0,
      optionalSelectedTotalPaise: 0,
      configuredTotalPaise: 0,
      overflowed: true,
    };
  }

  return {
    basePricePaise: Number(baseBig),
    mandatoryTotalPaise: Number(mandatoryBig),
    optionalSelectedTotalPaise: Number(optionalBig),
    configuredTotalPaise: Number(totalBig),
    overflowed: false,
  };
}
