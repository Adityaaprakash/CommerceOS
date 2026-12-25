import type { CreateStockAdjustmentRequest } from "@commerceos/api-client";

export type AdjustmentReason = Extract<
  CreateStockAdjustmentRequest["reasonCode"],
  "RESTOCK" | "COUNT_CORRECTION" | "DAMAGE_WRITE_OFF"
>;

export function parseAdjustmentDelta(
  raw: string,
  reason: AdjustmentReason | "",
): { readonly ok: true; readonly value: number } | { readonly ok: false; readonly error: string } {
  if (!/^-?\d+$/.test(raw.trim()))
    return { ok: false, error: "Enter a whole number without decimals or other symbols." };
  const value = Number(raw.trim());
  if (!Number.isSafeInteger(value) || value < -2147483648 || value > 2147483647)
    return { ok: false, error: "Enter a quantity within the supported 32-bit integer range." };
  if (value === 0)
    return { ok: false, error: "The adjustment must change stock by at least one unit." };
  if (reason === "RESTOCK" && value < 0)
    return { ok: false, error: "Restock requires a positive quantity." };
  if (reason === "DAMAGE_WRITE_OFF" && value > 0)
    return { ok: false, error: "Damage write-off requires a negative quantity." };
  return { ok: true, value };
}

export function validateAdjustmentNote(raw: string): string | null {
  const value = raw.trim().normalize("NFC");
  if (!value) return "Enter a reason for this adjustment.";
  if (value.length > 300) return "The reason must be 300 characters or fewer.";
  if (
    [...value].some((character) => {
      const code = character.codePointAt(0)!;
      return code <= 31 || (code >= 127 && code <= 159) || /\p{Cf}/u.test(character);
    })
  )
    return "The reason contains unsupported control or formatting characters.";
  return null;
}

export function parseThresholdInput(
  raw: string,
): { readonly ok: true; readonly value: number } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: false, error: "Enter a non-negative whole number for the threshold." };
  }
  if (!/^\d+$/.test(trimmed)) {
    return {
      ok: false,
      error: "Threshold must be a non-negative whole number without decimals or symbols.",
    };
  }
  const value = Number(trimmed);
  if (!Number.isSafeInteger(value) || value < 0 || value > 2147483647) {
    return {
      ok: false,
      error: "Threshold must be between 0 and 2147483647.",
    };
  }
  return { ok: true, value };
}
