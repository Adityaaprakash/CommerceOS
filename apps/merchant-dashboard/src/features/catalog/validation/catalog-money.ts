import { formatMinorCurrency } from "@commerceos/ui";

const MAX_SAFE_PAISE = Number.MAX_SAFE_INTEGER;
const INR_DECIMAL_PATTERN = /^(?:0|[1-9][0-9]*)(?:\.[0-9]{1,2})?$/;

export type ParseInrResult =
  | { readonly ok: true; readonly paise: number }
  | { readonly ok: false; readonly error: string };

/**
 * Parses an INR rupee decimal string directly into exact integer paise without floating-point
 * multiplication drift (e.g., "499" -> 49900, "1499.50" -> 149950, "0.10" -> 10).
 * Rejects empty values, negative amounts, scientific notation, currency symbols, and >2 decimals.
 */
export function parseInrToPaise(
  raw: string,
  options?: { readonly allowZero?: boolean },
): ParseInrResult {
  const allowZero = options?.allowZero ?? true;
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: false, error: "Enter an amount in INR (for example, 499 or 1499.50)." };
  }
  if (!INR_DECIMAL_PATTERN.test(trimmed)) {
    return {
      ok: false,
      error: "Use digits with at most 2 decimal places (no symbols, commas, or negative values).",
    };
  }
  const [wholePart = "0", fracPart = ""] = trimmed.split(".");
  const normalizedFrac = fracPart.padEnd(2, "0");

  try {
    const paiseBig = BigInt(wholePart) * 100n + BigInt(normalizedFrac);
    if (paiseBig > BigInt(MAX_SAFE_PAISE)) {
      return { ok: false, error: "Amount exceeds the maximum supported value." };
    }
    const paise = Number(paiseBig);
    if (!Number.isSafeInteger(paise)) {
      return { ok: false, error: "Amount exceeds the maximum supported value." };
    }
    if (!allowZero && paise === 0) {
      return { ok: false, error: "Amount must be greater than ₹0.00." };
    }
    return { ok: true, paise };
  } catch {
    return { ok: false, error: "Enter a valid INR amount." };
  }
}

/**
 * Converts exact integer paise into a plain editable INR decimal string without grouping commas
 * or floating-point rounding (e.g., 149950 -> "1499.50", 49900 -> "499.00").
 */
export function formatPaiseToInput(paise: number): string {
  if (!Number.isSafeInteger(paise) || paise < 0) {
    return "";
  }
  const paiseBig = BigInt(paise);
  const whole = paiseBig / 100n;
  const frac = (paiseBig % 100n).toString().padStart(2, "0");
  return `${whole.toString()}.${frac}`;
}

export function formatMinorInr(paise: number): string {
  return formatMinorCurrency(paise, "INR");
}
