import type {
  CreateShippingZoneRequest,
  ShippingConnectionStatus,
  ShippingConnectionValidationStatus,
  ShippingMode,
  ShippingRateMethod,
  ShippingZoneResponse,
} from "@commerceos/api-client";
import {
  formatMinorInr,
  formatPaiseToInput,
  parseInrToPaise,
} from "../../catalog/validation/catalog-money";

const PIN_PATTERN = /^[1-9][0-9]{5}$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
const SHIPROCKET_ACCOUNT_PATTERN = /^[A-Za-z0-9_.@+-]{2,128}$/;
const SHIPROCKET_EMAIL_PATTERN = /^[^\s@]{1,64}@[^\s@]{1,63}\.[^\s@]{2,63}$/;

export interface WeightSlabFormRow {
  readonly minimumExclusiveGrams: string;
  readonly maximumInclusiveGrams: string;
  readonly chargeInr: string;
}

export interface ShippingZoneFormState {
  readonly name: string;
  readonly pinsText: string;
  readonly method: ShippingRateMethod;
  readonly flatChargeInr: string;
  readonly freeShippingThresholdInr: string;
  readonly shippingTaxRuleId: string;
  readonly slabs: readonly WeightSlabFormRow[];
  readonly codEnabled: boolean;
  readonly codAllowCustomItems: boolean;
  readonly codFeeInr: string;
  readonly codMinimumInr: string;
  readonly codMaximumInr: string;
  readonly codTaxRuleId: string;
  readonly active: boolean;
}

export function createEmptyShippingZoneForm(): ShippingZoneFormState {
  return {
    name: "",
    pinsText: "",
    method: "FLAT",
    flatChargeInr: "99.00",
    freeShippingThresholdInr: "",
    shippingTaxRuleId: "",
    slabs: [
      {
        minimumExclusiveGrams: "0",
        maximumInclusiveGrams: "500",
        chargeInr: "79.00",
      },
    ],
    codEnabled: true,
    codAllowCustomItems: false,
    codFeeInr: "49.00",
    codMinimumInr: "",
    codMaximumInr: "",
    codTaxRuleId: "",
    active: true,
  };
}

function asRecord(value: unknown): Record<string, unknown> {
  return value && typeof value === "object" && !Array.isArray(value)
    ? (value as Record<string, unknown>)
    : {};
}

function asOptionalPaiseInput(value: unknown): string {
  return typeof value === "number" && Number.isSafeInteger(value) && value >= 0
    ? formatPaiseToInput(value)
    : "";
}

export function shippingZoneToForm(zone: ShippingZoneResponse): ShippingZoneFormState {
  const postal = asRecord(zone.postalRules);
  const pins = Array.isArray(postal.pins)
    ? postal.pins.filter((p): p is string => typeof p === "string")
    : [];
  const rates = asRecord(zone.rateRules);
  const cod = asRecord(zone.codRules);
  const rawSlabs = Array.isArray(rates.slabs) ? rates.slabs : [];

  const slabs: WeightSlabFormRow[] =
    rawSlabs.length > 0
      ? rawSlabs.map((item) => {
          const s = asRecord(item);
          return {
            minimumExclusiveGrams:
              typeof s.minimumExclusiveGrams === "number" ? String(s.minimumExclusiveGrams) : "0",
            maximumInclusiveGrams:
              typeof s.maximumInclusiveGrams === "number" ? String(s.maximumInclusiveGrams) : "",
            chargeInr: asOptionalPaiseInput(s.chargePaise),
          };
        })
      : [
          {
            minimumExclusiveGrams: "0",
            maximumInclusiveGrams: "500",
            chargeInr: "79.00",
          },
        ];

  return {
    name: zone.name ?? "",
    pinsText: pins.join(", "),
    method: zone.method === "WEIGHT_SLAB" ? "WEIGHT_SLAB" : "FLAT",
    flatChargeInr:
      rates.flatChargePaise !== undefined ? asOptionalPaiseInput(rates.flatChargePaise) : "0.00",
    freeShippingThresholdInr: asOptionalPaiseInput(rates.freeShippingThresholdPaise),
    shippingTaxRuleId: typeof rates.shippingTaxRuleId === "string" ? rates.shippingTaxRuleId : "",
    slabs,
    codEnabled: cod.enabled === true,
    codAllowCustomItems: cod.allowCustomItems === true,
    codFeeInr: asOptionalPaiseInput(cod.feePaise),
    codMinimumInr: asOptionalPaiseInput(cod.minimumPaise),
    codMaximumInr: asOptionalPaiseInput(cod.maximumPaise),
    codTaxRuleId: typeof cod.taxRuleId === "string" ? cod.taxRuleId : "",
    active: zone.active !== false,
  };
}

export function parsePinsInput(
  raw: string,
): { readonly ok: true; readonly pins: string[] } | { readonly ok: false; readonly error: string } {
  const tokens = raw
    .split(/[\s,;]+/)
    .map((t) => t.trim())
    .filter(Boolean);
  if (tokens.length === 0) {
    return { ok: false, error: "Enter at least one 6-digit Indian PIN code." };
  }
  if (tokens.length > 1000) {
    return { ok: false, error: "A shipping zone can contain at most 1,000 PIN codes." };
  }
  const seen = new Set<string>();
  const duplicates: string[] = [];
  for (const pin of tokens) {
    if (!PIN_PATTERN.test(pin)) {
      return {
        ok: false,
        error: `Invalid Indian PIN code '${pin}'. Use 6 digits not starting with 0.`,
      };
    }
    if (seen.has(pin)) {
      duplicates.push(pin);
    } else {
      seen.add(pin);
    }
  }
  if (duplicates.length > 0) {
    return {
      ok: false,
      error: `Remove duplicate PIN code(s): ${Array.from(new Set(duplicates)).slice(0, 5).join(", ")}.`,
    };
  }
  return { ok: true, pins: Array.from(seen) };
}

function parseNonNegInt(raw: string): number | null {
  const trimmed = raw.trim();
  if (!/^[0-9]+$/.test(trimmed)) return null;
  const val = Number.parseInt(trimmed, 10);
  return Number.isSafeInteger(val) && val >= 0 && val <= 2_147_483_647 ? val : null;
}

export function validateAndBuildShippingZonePayload(form: ShippingZoneFormState): {
  readonly errors: Record<string, string>;
  readonly payload?: CreateShippingZoneRequest;
} {
  const errors: Record<string, string> = {};

  const name = form.name.trim();
  if (!name) {
    errors.name = "Zone name is required.";
  } else if (name.length > 120) {
    errors.name = "Zone name must not exceed 120 characters.";
  }

  const pinsResult = parsePinsInput(form.pinsText);
  if (!pinsResult.ok) {
    errors.pinsText = pinsResult.error;
  }

  const rateRules: Record<string, unknown> = {};
  if (form.freeShippingThresholdInr.trim()) {
    const thr = parseInrToPaise(form.freeShippingThresholdInr, { allowZero: true });
    if (!thr.ok) {
      errors.freeShippingThresholdInr = thr.error;
    } else {
      rateRules.freeShippingThresholdPaise = thr.paise;
    }
  }

  const shippingTaxRuleId = form.shippingTaxRuleId.trim();
  if (shippingTaxRuleId) {
    if (!UUID_PATTERN.test(shippingTaxRuleId)) {
      errors.shippingTaxRuleId = "Select a valid tax rule or enter a valid UUID.";
    } else {
      rateRules.shippingTaxRuleId = shippingTaxRuleId;
    }
  }

  if (form.method === "FLAT") {
    const flat = parseInrToPaise(form.flatChargeInr, { allowZero: true });
    if (!flat.ok) {
      errors.flatChargeInr = flat.error;
    } else {
      rateRules.flatChargePaise = flat.paise;
    }
  } else {
    if (form.slabs.length === 0) {
      errors.slabs = "Add at least one weight slab.";
    } else if (form.slabs.length > 100) {
      errors.slabs = "At most 100 weight slabs are supported.";
    } else {
      const parsedSlabs: {
        minimumExclusiveGrams: number;
        maximumInclusiveGrams: number;
        chargePaise: number;
      }[] = [];
      let slabError: string | null = null;
      for (let i = 0; i < form.slabs.length; i += 1) {
        const row = form.slabs[i]!;
        const minG = parseNonNegInt(row.minimumExclusiveGrams);
        const maxG = parseNonNegInt(row.maximumInclusiveGrams);
        const charge = parseInrToPaise(row.chargeInr, { allowZero: true });
        if (minG === null || maxG === null) {
          slabError = `Slab ${i + 1}: enter whole non-negative integer grams.`;
          break;
        }
        if (maxG <= minG) {
          slabError = `Slab ${i + 1}: max grams must be strictly greater than min grams.`;
          break;
        }
        if (!charge.ok) {
          slabError = `Slab ${i + 1}: ${charge.error}`;
          break;
        }
        parsedSlabs.push({
          minimumExclusiveGrams: minG,
          maximumInclusiveGrams: maxG,
          chargePaise: charge.paise,
        });
      }
      if (!slabError) {
        const sorted = [...parsedSlabs].sort(
          (a, b) => a.minimumExclusiveGrams - b.minimumExclusiveGrams,
        );
        let prevMax = 0;
        for (const slab of sorted) {
          if (slab.minimumExclusiveGrams !== prevMax) {
            slabError =
              "Weight slabs must start at 0 g and remain contiguous with no gaps or overlaps.";
            break;
          }
          prevMax = slab.maximumInclusiveGrams;
        }
        if (!slabError) {
          rateRules.slabs = sorted;
        }
      }
      if (slabError) {
        errors.slabs = slabError;
      }
    }
  }

  const codRules: Record<string, unknown> = {
    enabled: form.codEnabled,
    allowCustomItems: form.codAllowCustomItems,
  };
  if (form.codFeeInr.trim()) {
    const fee = parseInrToPaise(form.codFeeInr, { allowZero: true });
    if (!fee.ok) {
      errors.codFeeInr = fee.error;
    } else {
      codRules.feePaise = fee.paise;
    }
  }
  let codMinPaise: number | undefined;
  let codMaxPaise: number | undefined;
  if (form.codMinimumInr.trim()) {
    const min = parseInrToPaise(form.codMinimumInr, { allowZero: true });
    if (!min.ok) {
      errors.codMinimumInr = min.error;
    } else {
      codMinPaise = min.paise;
      codRules.minimumPaise = min.paise;
    }
  }
  if (form.codMaximumInr.trim()) {
    const max = parseInrToPaise(form.codMaximumInr, { allowZero: true });
    if (!max.ok) {
      errors.codMaximumInr = max.error;
    } else {
      codMaxPaise = max.paise;
      codRules.maximumPaise = max.paise;
    }
  }
  if (codMinPaise !== undefined && codMaxPaise !== undefined && codMinPaise > codMaxPaise) {
    errors.codMaximumInr = "Maximum COD order amount must be greater than or equal to minimum.";
  }

  const codTaxRuleId = form.codTaxRuleId.trim();
  if (codTaxRuleId) {
    if (!UUID_PATTERN.test(codTaxRuleId)) {
      errors.codTaxRuleId = "Select a valid tax rule or enter a valid UUID.";
    } else {
      codRules.taxRuleId = codTaxRuleId;
    }
  }

  if (Object.keys(errors).length > 0 || !pinsResult.ok) {
    return { errors };
  }

  return {
    errors: {},
    payload: {
      name,
      postalRules: { pins: pinsResult.pins } as unknown as CreateShippingZoneRequest["postalRules"],
      method: form.method,
      rateRules: rateRules as unknown as CreateShippingZoneRequest["rateRules"],
      codRules: codRules as unknown as CreateShippingZoneRequest["codRules"],
      active: form.active,
    },
  };
}

export function summarizeShippingRate(zone: ShippingZoneResponse): string {
  const rates = asRecord(zone.rateRules);
  const thr =
    typeof rates.freeShippingThresholdPaise === "number"
      ? ` · Free >= ${formatMinorInr(rates.freeShippingThresholdPaise)}`
      : "";
  if (zone.method === "FLAT") {
    const fee = typeof rates.flatChargePaise === "number" ? rates.flatChargePaise : 0;
    return `Flat ${formatMinorInr(fee)}${thr}`;
  }
  const slabs = Array.isArray(rates.slabs) ? rates.slabs : [];
  return `${slabs.length} weight slab${slabs.length === 1 ? "" : "s"}${thr}`;
}

export function summarizeShippingCod(zone: ShippingZoneResponse): string {
  const cod = asRecord(zone.codRules);
  if (cod.enabled !== true) {
    return "COD disabled";
  }
  const fee = typeof cod.feePaise === "number" ? formatMinorInr(cod.feePaise) : "₹0.00";
  return `COD enabled · Fee ${fee}`;
}

export function getZonePinsCount(zone: ShippingZoneResponse): number {
  const postal = asRecord(zone.postalRules);
  return Array.isArray(postal.pins) ? postal.pins.length : 0;
}

export function hasControlOrBidi(raw: string): boolean {
  for (let i = 0; i < raw.length; i += 1) {
    const code = raw.charCodeAt(i);
    if (
      code <= 0x1f ||
      (code >= 0x7f && code <= 0x9f) ||
      (code >= 0x202a && code <= 0x202e) ||
      (code >= 0x2066 && code <= 0x2069)
    ) {
      return true;
    }
  }
  return false;
}

export function containsMaskedPlaceholder(raw: string): boolean {
  const upper = raw.toUpperCase();
  return raw.includes("****") || upper.includes("REDACTED") || raw.includes("••");
}

export interface ShippingConnectionFormState {
  readonly externalAccountId: string;
  readonly pickupLocationName: string;
  readonly apiEmail: string;
  readonly apiPassword: string;
  readonly webhookSecret: string;
  readonly acknowledgeLiveRisk: boolean;
}

export function validateShippingConnectionForm(
  form: ShippingConnectionFormState,
  mode: ShippingMode,
): Record<string, string> {
  const errors: Record<string, string> = {};

  const acct = form.externalAccountId.trim();
  if (!SHIPROCKET_ACCOUNT_PATTERN.test(acct) || hasControlOrBidi(acct)) {
    errors.externalAccountId = "Use 2 to 128 letters, digits, dots, underscores, @, +, or hyphens.";
  }

  const pickup = form.pickupLocationName.trim();
  if (!pickup || pickup.length > 128 || hasControlOrBidi(pickup)) {
    errors.pickupLocationName = "Pickup location name must be 1 to 128 characters.";
  }

  const email = form.apiEmail.trim().toLowerCase();
  if (!email) {
    errors.apiEmail = "Shiprocket API email is required.";
  } else if (containsMaskedPlaceholder(email)) {
    errors.apiEmail = "Enter the full API email address rather than a masked placeholder.";
  } else if (
    email.length > 128 ||
    !SHIPROCKET_EMAIL_PATTERN.test(email) ||
    hasControlOrBidi(email)
  ) {
    errors.apiEmail = "Enter a valid Shiprocket API email address (max 128 chars).";
  }

  const password = form.apiPassword;
  if (!password || !password.trim()) {
    errors.apiPassword = "Shiprocket API password is required.";
  } else if (containsMaskedPlaceholder(password)) {
    errors.apiPassword = "Enter a real API password rather than a masked placeholder.";
  } else if (password.length < 8 || password.length > 128 || hasControlOrBidi(password)) {
    errors.apiPassword = "API password must be 8 to 128 characters with no control characters.";
  }

  const wh = form.webhookSecret.trim();
  if (wh) {
    if (containsMaskedPlaceholder(wh)) {
      errors.webhookSecret = "Enter a real webhook secret or leave blank to keep existing.";
    } else if (wh.length < 12 || wh.length > 128 || hasControlOrBidi(wh)) {
      errors.webhookSecret =
        "Webhook secret must be 12 to 128 characters when supplied (or leave blank to keep existing).";
    }
  }

  if (mode === "LIVE" && !form.acknowledgeLiveRisk) {
    errors.acknowledgeLiveRisk =
      "Confirm you understand LIVE Shiprocket credentials affect real courier operations.";
  }

  return errors;
}

export function formatShippingModeLabel(mode: ShippingMode): string {
  return mode === "LIVE" ? "LIVE — Production" : "TEST — Sandbox";
}

export function formatShippingConnStatusLabel(
  status: ShippingConnectionStatus | undefined,
): string {
  switch (status) {
    case "ACTIVE":
      return "Active";
    case "DISABLED":
      return "Disabled";
    default:
      return "Not configured";
  }
}

export function formatShippingValidationLabel(
  status: ShippingConnectionValidationStatus | undefined,
): string {
  switch (status) {
    case "VERIFIED":
      return "Verified";
    case "INVALID":
      return "Invalid";
    case "UNVERIFIED":
      return "Unverified";
    default:
      return "Not tested";
  }
}

export function formatShippingTimestampIst(iso: string | undefined): string {
  if (!iso) return "Never";
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) return iso;
  return `${new Intl.DateTimeFormat("en-IN", {
    timeZone: "Asia/Kolkata",
    day: "2-digit",
    month: "short",
    year: "numeric",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
  }).format(parsed)} IST`;
}
