import { formatMinorCurrency } from "@commerceos/ui";
import type { PublicProductAddon } from "@commerceos/api-client";
import { isValidMediaId } from "./media";

export type CustomizationAddonType = "TEXT" | "NUMBER" | "OPTION_COMPONENT";
export type TextCharacterClassCode =
  | "PRINT_LATIN_UPPER_DIGITS"
  | "LATIN_ALPHANUMERIC_BASIC"
  | "UNICODE_LETTERS_MARKS_DIGITS_BASIC";

export interface ProductCustomizationFieldModel {
  readonly addonId: string;
  readonly code: string;
  readonly type: CustomizationAddonType;
  readonly label: string;
  readonly pricePaise: number;
  readonly currency: "INR";
  readonly formattedPriceDelta: string;
  readonly required: boolean;
  readonly minGraphemes: number;
  readonly maxGraphemes: number;
  readonly characterClass: TextCharacterClassCode;
  readonly uppercaseFold: boolean;
  readonly minDigits: number;
  readonly maxDigits: number;
  readonly componentVariantId: string | null;
  readonly componentSku: string | null;
}

export interface CustomizationSelectionPayloadItem {
  readonly addonId: string;
  readonly inputValue: string;
}

export type CustomizationDraftMap = Readonly<Record<string, string | boolean>>;
export type CustomizationFieldErrorMap = Readonly<Record<string, string>>;

export interface CustomizationValidationResult {
  readonly valid: boolean;
  readonly fieldErrors: CustomizationFieldErrorMap;
  readonly globalErrors: readonly string[];
  readonly selections: readonly CustomizationSelectionPayloadItem[];
}

export interface LocalCustomizationSummary {
  readonly baseUnitPricePaise: number;
  readonly addonUnitDeltaPaise: number;
  readonly configuredUnitPricePaise: number;
  readonly lineSubtotalPaise: number;
  readonly quantity: number;
  readonly overflow: boolean;
  readonly lines: ReadonlyArray<{
    readonly addonId: string;
    readonly label: string;
    readonly displayValue: string;
    readonly pricePaise: number;
    readonly formattedCharge: string;
  }>;
}

const MAX_RAW_TEXT_UTF16_UNITS = 160;
const MAX_SAFE_PAISE = Number.MAX_SAFE_INTEGER;
const STRICT_NUMBER_RE = /^[0-9]{1,2}$/;
const MARKUP_OR_EVENT_RE =
  /<\s*\/?[a-zA-Z!][^>]*>|\bon[a-z]+\s*=|(javascript|data|vbscript|file)\s*:/i;

function sanitizeAddonLabel(raw: unknown, maxLen: number): string | null {
  if (typeof raw !== "string") {
    return null;
  }
  const cleaned = raw.replace(/\s+/g, " ").trim();
  if (cleaned.length === 0 || MARKUP_OR_EVENT_RE.test(cleaned)) {
    return null;
  }
  return cleaned.length > maxLen ? cleaned.slice(0, maxLen) : cleaned;
}

export function adaptProductAddons(
  rawAddons: readonly PublicProductAddon[] | undefined,
): readonly ProductCustomizationFieldModel[] {
  if (!Array.isArray(rawAddons) || rawAddons.length === 0) {
    return [];
  }
  const out: ProductCustomizationFieldModel[] = [];
  const seen = new Set<string>();
  for (const raw of rawAddons) {
    if (!raw || !isValidMediaId(raw.addonId)) {
      continue;
    }
    const addonId = raw.addonId.trim().toLowerCase();
    if (seen.has(addonId)) {
      continue;
    }
    const currency = raw.currency ?? "INR";
    if (currency !== "INR") {
      continue;
    }
    const type: CustomizationAddonType | null =
      raw.type === "TEXT" || raw.type === "NUMBER" || raw.type === "OPTION_COMPONENT"
        ? raw.type
        : null;
    const code = sanitizeAddonLabel(raw.code, 64);
    const label = sanitizeAddonLabel(raw.label, 120);
    if (
      !type ||
      !code ||
      !label ||
      typeof raw.pricePaise !== "number" ||
      !Number.isSafeInteger(raw.pricePaise) ||
      raw.pricePaise < 0
    ) {
      continue;
    }
    seen.add(addonId);
    const c = raw.constraints;
    const characterClass: TextCharacterClassCode =
      c?.characterClass === "LATIN_ALPHANUMERIC_BASIC" ||
      c?.characterClass === "UNICODE_LETTERS_MARKS_DIGITS_BASIC"
        ? c.characterClass
        : "PRINT_LATIN_UPPER_DIGITS";
    const minGraphemes =
      typeof c?.minGraphemes === "number" && c.minGraphemes >= 1 ? c.minGraphemes : 1;
    const maxGraphemes =
      typeof c?.maxGraphemes === "number" && c.maxGraphemes >= minGraphemes
        ? Math.min(c.maxGraphemes, 20)
        : 20;
    const minDigits = typeof c?.minDigits === "number" && c.minDigits >= 1 ? c.minDigits : 1;
    const maxDigits =
      typeof c?.maxDigits === "number" && c.maxDigits >= minDigits ? Math.min(c.maxDigits, 2) : 2;

    out.push({
      addonId,
      code,
      type,
      label,
      pricePaise: raw.pricePaise,
      currency: "INR",
      formattedPriceDelta:
        raw.pricePaise === 0 ? "Included" : `+${formatMinorCurrency(raw.pricePaise, "INR")}`,
      required: Boolean(c?.required),
      minGraphemes,
      maxGraphemes,
      characterClass,
      uppercaseFold: Boolean(c?.uppercaseFold),
      minDigits,
      maxDigits,
      componentVariantId: isValidMediaId(raw.componentVariantId)
        ? raw.componentVariantId.trim().toLowerCase()
        : null,
      componentSku: sanitizeAddonLabel(raw.componentSku, 64),
    });
  }
  return out;
}

export function countGraphemes(text: string): number {
  if (!text) {
    return 0;
  }
  if (typeof Intl !== "undefined" && typeof Intl.Segmenter === "function") {
    const segmenter = new Intl.Segmenter("und", { granularity: "grapheme" });
    let count = 0;
    for (const _segment of segmenter.segment(text)) {
      void _segment;
      count++;
    }
    return count;
  }
  return Array.from(text).length;
}

function hasUnpairedSurrogates(text: string): boolean {
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = text.charCodeAt(i + 1);
      if (i + 1 >= text.length || next < 0xdc00 || next > 0xdfff) {
        return true;
      }
      i++;
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      return true;
    }
  }
  return false;
}

const FORMAT_OR_SPACE_RE = /[\p{Cf}]/u;
const NON_ASCII_SPACE_SEPARATOR_RE = /[^\x20\S]/u;
const UNICODE_LETTER_OR_MARK_RE = /[\p{L}\p{Mc}\p{Mn}]/u;

function hasProhibitedCodePoints(text: string): boolean {
  for (const ch of text) {
    const cp = ch.codePointAt(0)!;
    if (
      cp <= 0x1f ||
      (cp >= 0x7f && cp <= 0x9f) ||
      (cp >= 0x202a && cp <= 0x202e) ||
      (cp >= 0x2066 && cp <= 0x2069) ||
      cp === 0x200e ||
      cp === 0x200f ||
      cp === 0x061c ||
      FORMAT_OR_SPACE_RE.test(ch) ||
      (cp !== 0x20 && NON_ASCII_SPACE_SEPARATOR_RE.test(ch))
    ) {
      return true;
    }
  }
  return false;
}

function isDigitOrBasicPunct(cp: number): boolean {
  return (cp >= 0x30 && cp <= 0x39) || cp === 0x20 || cp === 0x2d || cp === 0x2e;
}

function permitsCodePoint(ch: string, cls: TextCharacterClassCode): boolean {
  const cp = ch.codePointAt(0)!;
  if (cls === "PRINT_LATIN_UPPER_DIGITS") {
    return (cp >= 0x41 && cp <= 0x5a) || isDigitOrBasicPunct(cp);
  }
  if (cls === "LATIN_ALPHANUMERIC_BASIC") {
    return (
      (cp >= 0x41 && cp <= 0x5a) ||
      (cp >= 0x61 && cp <= 0x7a) ||
      cp === 0x27 ||
      isDigitOrBasicPunct(cp)
    );
  }
  return UNICODE_LETTER_OR_MARK_RE.test(ch) || isDigitOrBasicPunct(cp);
}

function foldAsciiLowercase(text: string): string {
  let out = "";
  for (let i = 0; i < text.length; i++) {
    const code = text.charCodeAt(i);
    out += code >= 0x61 && code <= 0x7a ? String.fromCharCode(code - 32) : text[i];
  }
  return out;
}

export function describeCharacterRule(field: ProductCustomizationFieldModel): string {
  if (field.type === "NUMBER") {
    return field.minDigits === field.maxDigits
      ? `Enter ${field.minDigits} digit(s) (0–9)`
      : `Enter ${field.minDigits}–${field.maxDigits} digits (0–9, leading zero preserved)`;
  }
  if (field.type === "TEXT") {
    const classLabel =
      field.characterClass === "PRINT_LATIN_UPPER_DIGITS"
        ? field.uppercaseFold
          ? "Letters (auto-capitalized), digits, spaces, hyphen or period"
          : "Uppercase A–Z, digits, spaces, hyphen or period"
        : field.characterClass === "LATIN_ALPHANUMERIC_BASIC"
          ? "A–Z, a–z, digits, spaces, apostrophe, hyphen or period"
          : "Letters, marks, digits, spaces, hyphen or period";
    return `${classLabel} · ${field.minGraphemes}–${field.maxGraphemes} characters`;
  }
  return "Optional add-on component";
}

export function validateCustomizationDraft(
  fields: readonly ProductCustomizationFieldModel[],
  draft: CustomizationDraftMap,
): CustomizationValidationResult {
  const fieldErrors: Record<string, string> = {};
  const globalErrors: string[] = [];
  const selections: CustomizationSelectionPayloadItem[] = [];

  for (const field of fields) {
    const rawVal = draft[field.addonId];
    if (field.type === "OPTION_COMPONENT") {
      const checked = rawVal === true;
      if (checked) {
        selections.push({ addonId: field.addonId, inputValue: "SELECTED" });
      } else if (field.required) {
        fieldErrors[field.addonId] = `${field.label} is required.`;
      }
      continue;
    }

    const rawText = typeof rawVal === "string" ? rawVal : "";
    if (field.type === "TEXT") {
      if (rawText.trim().length === 0) {
        if (field.required) {
          fieldErrors[field.addonId] = `${field.label} is required.`;
        }
        continue;
      }
      if (rawText.length > MAX_RAW_TEXT_UTF16_UNITS) {
        fieldErrors[field.addonId] = `Input exceeds ${MAX_RAW_TEXT_UTF16_UNITS} UTF-16 units.`;
        continue;
      }
      if (hasUnpairedSurrogates(rawText) || hasProhibitedCodePoints(rawText)) {
        fieldErrors[field.addonId] =
          "Contains prohibited control, BiDi, or invisible formatting characters.";
        continue;
      }
      const trimmed = rawText.trim().normalize("NFC");
      const canonical =
        field.uppercaseFold && field.characterClass === "PRINT_LATIN_UPPER_DIGITS"
          ? foldAsciiLowercase(trimmed)
          : trimmed;
      const graphemes = countGraphemes(canonical);
      if (graphemes < field.minGraphemes) {
        fieldErrors[field.addonId] = `Enter at least ${field.minGraphemes} character(s).`;
        continue;
      }
      if (graphemes > field.maxGraphemes) {
        fieldErrors[field.addonId] = `Must not exceed ${field.maxGraphemes} character(s).`;
        continue;
      }
      let disallowed = false;
      for (const ch of canonical) {
        if (!permitsCodePoint(ch, field.characterClass)) {
          disallowed = true;
          break;
        }
      }
      if (disallowed) {
        fieldErrors[field.addonId] =
          field.characterClass === "PRINT_LATIN_UPPER_DIGITS"
            ? "Use only uppercase A–Z, digits, spaces, hyphen (-), or period (.)."
            : field.characterClass === "LATIN_ALPHANUMERIC_BASIC"
              ? "Use only letters, digits, spaces, apostrophe ('), hyphen (-), or period (.)."
              : "Contains unsupported characters for this field.";
        continue;
      }
      selections.push({ addonId: field.addonId, inputValue: canonical });
      continue;
    }

    // NUMBER field (strict ASCII digit string preserving leading zeros)
    if (rawText.length === 0) {
      if (field.required) {
        fieldErrors[field.addonId] = `${field.label} is required.`;
      }
      continue;
    }
    if (!STRICT_NUMBER_RE.test(rawText)) {
      fieldErrors[field.addonId] = "Enter digits only (0–9) with no spaces, signs, or decimals.";
      continue;
    }
    if (rawText.length < field.minDigits || rawText.length > field.maxDigits) {
      fieldErrors[field.addonId] =
        `Enter between ${field.minDigits} and ${field.maxDigits} digits.`;
      continue;
    }
    selections.push({ addonId: field.addonId, inputValue: rawText });
  }

  return {
    valid: Object.keys(fieldErrors).length === 0 && globalErrors.length === 0,
    fieldErrors,
    globalErrors,
    selections,
  };
}

export function buildLocalCustomizationSummary(
  baseUnitPricePaise: number,
  fields: readonly ProductCustomizationFieldModel[],
  selections: readonly CustomizationSelectionPayloadItem[],
  quantity: number,
): LocalCustomizationSummary {
  const byId = new Map(fields.map((f) => [f.addonId, f]));
  let addonUnitDeltaPaise = 0;
  let overflow = false;
  const lines: Array<{
    readonly addonId: string;
    readonly label: string;
    readonly displayValue: string;
    readonly pricePaise: number;
    readonly formattedCharge: string;
  }> = [];

  for (const sel of selections) {
    const field = byId.get(sel.addonId);
    if (!field) {
      continue;
    }
    if (addonUnitDeltaPaise + field.pricePaise > MAX_SAFE_PAISE) {
      overflow = true;
    } else {
      addonUnitDeltaPaise += field.pricePaise;
    }
    lines.push({
      addonId: field.addonId,
      label: field.label,
      displayValue: field.type === "OPTION_COMPONENT" ? "Added" : sel.inputValue,
      pricePaise: field.pricePaise,
      formattedCharge:
        field.pricePaise === 0 ? "Included" : `+${formatMinorCurrency(field.pricePaise, "INR")}`,
    });
  }

  const safeQty = Number.isInteger(quantity) && quantity >= 1 ? quantity : 1;
  const configuredUnitPricePaise = baseUnitPricePaise + addonUnitDeltaPaise;
  if (!Number.isSafeInteger(configuredUnitPricePaise)) {
    overflow = true;
  }
  const lineSubtotalPaise = configuredUnitPricePaise * safeQty;
  if (!Number.isSafeInteger(lineSubtotalPaise)) {
    overflow = true;
  }

  return {
    baseUnitPricePaise,
    addonUnitDeltaPaise,
    configuredUnitPricePaise: overflow ? baseUnitPricePaise : configuredUnitPricePaise,
    lineSubtotalPaise: overflow ? baseUnitPricePaise : lineSubtotalPaise,
    quantity: safeQty,
    overflow,
    lines,
  };
}

export function mapServerViolationsToFields(
  violations: readonly {
    readonly pointer?: string;
    readonly field?: string;
    readonly code?: string;
    readonly message?: string;
  }[],
  submittedSelections: readonly CustomizationSelectionPayloadItem[],
  fields: readonly ProductCustomizationFieldModel[],
): {
  readonly fieldErrors: CustomizationFieldErrorMap;
  readonly globalErrors: readonly string[];
} {
  const fieldErrors: Record<string, string> = {};
  const globalErrors: string[] = [];

  for (const v of violations) {
    const ptr =
      typeof v.pointer === "string" ? v.pointer : typeof v.field === "string" ? v.field : "";
    const msg =
      typeof v.message === "string" && v.message.trim().length > 0
        ? v.message.trim()
        : "Invalid customization value.";

    const match = /^\/selections\/(\d+)(?:\/|$)/.exec(ptr);
    if (match) {
      const idx = Number.parseInt(match[1]!, 10);
      const target = submittedSelections[idx];
      if (target) {
        fieldErrors[target.addonId] = msg;
        continue;
      }
    }

    if (v.code === "REQUIRED_ADDON_MISSING") {
      const missing = fields.find(
        (f) =>
          f.required &&
          !submittedSelections.some((s) => s.addonId === f.addonId) &&
          msg.includes(f.code),
      );
      if (missing) {
        fieldErrors[missing.addonId] = msg;
        continue;
      }
    }
    globalErrors.push(msg);
  }

  return { fieldErrors, globalErrors };
}
