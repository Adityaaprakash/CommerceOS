import { formatMinorCurrency } from "@commerceos/ui";

const MAJOR_INR_INPUT_RE = /^\d+(?:\.\d{1,2})?$/;
const MAX_WHOLE_RUPEES_FOR_SAFE_PAISE = Math.floor(Number.MAX_SAFE_INTEGER / 100);
const MAX_REMAINDER_AT_CEILING = Number.MAX_SAFE_INTEGER % 100;

export type ParseMajorPriceResult =
  | { readonly ok: true; readonly paise: number }
  | { readonly ok: false; readonly message: string };

/**
 * Converts user-entered INR major-unit strings (for example "1,499" or "999.50")
 * into exact integer minor-unit paise without floating-point rounding drift.
 */
export function parseMajorInrToPaise(rawInput: string): ParseMajorPriceResult {
  const cleaned = rawInput.replace(/[₹,\s]/g, "").trim();
  if (cleaned.length === 0) {
    return { ok: false, message: "Enter a price amount." };
  }
  if (cleaned.startsWith("-")) {
    return { ok: false, message: "Price must be zero or greater." };
  }
  if (!MAJOR_INR_INPUT_RE.test(cleaned)) {
    return {
      ok: false,
      message: "Enter a valid non-negative INR amount with up to two decimal places.",
    };
  }

  const [wholePart, fracPart = ""] = cleaned.split(".");
  if (!wholePart || wholePart.length > 16) {
    return { ok: false, message: "Price exceeds supported limits." };
  }
  const wholeNumber = Number.parseInt(wholePart, 10);
  if (!Number.isSafeInteger(wholeNumber) || wholeNumber > MAX_WHOLE_RUPEES_FOR_SAFE_PAISE) {
    return { ok: false, message: "Price exceeds supported limits." };
  }

  const paiseDigits = fracPart.padEnd(2, "0");
  const subUnit = Number.parseInt(paiseDigits, 10);
  if (wholeNumber === MAX_WHOLE_RUPEES_FOR_SAFE_PAISE && subUnit > MAX_REMAINDER_AT_CEILING) {
    return { ok: false, message: "Price exceeds supported limits." };
  }
  const totalPaise = wholeNumber * 100 + subUnit;
  if (!Number.isSafeInteger(totalPaise) || totalPaise < 0) {
    return { ok: false, message: "Price exceeds supported limits." };
  }

  return { ok: true, paise: totalPaise };
}

/**
 * Converts integer INR paise to a clean major-unit input string without floating-point math.
 */
export function formatPaiseToMajorInput(paise: number | null | undefined): string {
  if (typeof paise !== "number" || !Number.isSafeInteger(paise) || paise < 0) {
    return "";
  }
  const whole = Math.floor(paise / 100);
  const remainder = paise % 100;
  if (remainder === 0) {
    return String(whole);
  }
  return `${whole}.${String(remainder).padStart(2, "0")}`;
}

export function formatPaiseRangeLabel(
  minPaise: number | null,
  maxPaise: number | null,
  currency: "INR" = "INR",
): string | null {
  if (minPaise === null && maxPaise === null) {
    return null;
  }
  if (minPaise !== null && maxPaise !== null) {
    return `${formatMinorCurrency(minPaise, currency)} – ${formatMinorCurrency(maxPaise, currency)}`;
  }
  if (minPaise !== null) {
    return `From ${formatMinorCurrency(minPaise, currency)}`;
  }
  return `Up to ${formatMinorCurrency(maxPaise!, currency)}`;
}
