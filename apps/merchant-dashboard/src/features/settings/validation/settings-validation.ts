import {
  type GstRegistrationType,
  type MerchantSettingsResponse,
  type ProductTaxClass,
  type TaxRuleResponse,
  type TaxRuleStatus,
  type UpdateMerchantSettingsRequest,
} from "@commerceos/api-client";
import { formatPaiseToInput, parseInrToPaise } from "../../catalog/validation/catalog-money";

export interface IndiaStateOption {
  readonly gstCode: string;
  readonly alphaCode: string;
  readonly displayName: string;
  readonly utgstJurisdiction: boolean;
}

/**
 * Mirrors backend `IndiaStateCode` excluding `97` (`OTHER_TERRITORY`), which `TenantSettingsService`
 * and `GstinValidator` disallow for registered supplier state codes and GSTIN prefixes.
 */
export const INDIA_STATE_OPTIONS: readonly IndiaStateOption[] = [
  { gstCode: "01", alphaCode: "JK", displayName: "Jammu and Kashmir", utgstJurisdiction: false },
  { gstCode: "02", alphaCode: "HP", displayName: "Himachal Pradesh", utgstJurisdiction: false },
  { gstCode: "03", alphaCode: "PB", displayName: "Punjab", utgstJurisdiction: false },
  { gstCode: "04", alphaCode: "CH", displayName: "Chandigarh", utgstJurisdiction: true },
  { gstCode: "05", alphaCode: "UK", displayName: "Uttarakhand", utgstJurisdiction: false },
  { gstCode: "06", alphaCode: "HR", displayName: "Haryana", utgstJurisdiction: false },
  { gstCode: "07", alphaCode: "DL", displayName: "Delhi", utgstJurisdiction: false },
  { gstCode: "08", alphaCode: "RJ", displayName: "Rajasthan", utgstJurisdiction: false },
  { gstCode: "09", alphaCode: "UP", displayName: "Uttar Pradesh", utgstJurisdiction: false },
  { gstCode: "10", alphaCode: "BR", displayName: "Bihar", utgstJurisdiction: false },
  { gstCode: "11", alphaCode: "SK", displayName: "Sikkim", utgstJurisdiction: false },
  { gstCode: "12", alphaCode: "AR", displayName: "Arunachal Pradesh", utgstJurisdiction: false },
  { gstCode: "13", alphaCode: "NL", displayName: "Nagaland", utgstJurisdiction: false },
  { gstCode: "14", alphaCode: "MN", displayName: "Manipur", utgstJurisdiction: false },
  { gstCode: "15", alphaCode: "MZ", displayName: "Mizoram", utgstJurisdiction: false },
  { gstCode: "16", alphaCode: "TR", displayName: "Tripura", utgstJurisdiction: false },
  { gstCode: "17", alphaCode: "ML", displayName: "Meghalaya", utgstJurisdiction: false },
  { gstCode: "18", alphaCode: "AS", displayName: "Assam", utgstJurisdiction: false },
  { gstCode: "19", alphaCode: "WB", displayName: "West Bengal", utgstJurisdiction: false },
  { gstCode: "20", alphaCode: "JH", displayName: "Jharkhand", utgstJurisdiction: false },
  { gstCode: "21", alphaCode: "OD", displayName: "Odisha", utgstJurisdiction: false },
  { gstCode: "22", alphaCode: "CG", displayName: "Chhattisgarh", utgstJurisdiction: false },
  { gstCode: "23", alphaCode: "MP", displayName: "Madhya Pradesh", utgstJurisdiction: false },
  { gstCode: "24", alphaCode: "GJ", displayName: "Gujarat", utgstJurisdiction: false },
  {
    gstCode: "26",
    alphaCode: "DH",
    displayName: "Dadra and Nagar Haveli and Daman and Diu",
    utgstJurisdiction: true,
  },
  { gstCode: "27", alphaCode: "MH", displayName: "Maharashtra", utgstJurisdiction: false },
  { gstCode: "29", alphaCode: "KA", displayName: "Karnataka", utgstJurisdiction: false },
  { gstCode: "30", alphaCode: "GA", displayName: "Goa", utgstJurisdiction: false },
  { gstCode: "31", alphaCode: "LD", displayName: "Lakshadweep", utgstJurisdiction: true },
  { gstCode: "32", alphaCode: "KL", displayName: "Kerala", utgstJurisdiction: false },
  { gstCode: "33", alphaCode: "TN", displayName: "Tamil Nadu", utgstJurisdiction: false },
  { gstCode: "34", alphaCode: "PY", displayName: "Puducherry", utgstJurisdiction: false },
  {
    gstCode: "35",
    alphaCode: "AN",
    displayName: "Andaman and Nicobar Islands",
    utgstJurisdiction: true,
  },
  { gstCode: "36", alphaCode: "TS", displayName: "Telangana", utgstJurisdiction: false },
  { gstCode: "37", alphaCode: "AP", displayName: "Andhra Pradesh", utgstJurisdiction: false },
  { gstCode: "38", alphaCode: "LA", displayName: "Ladakh", utgstJurisdiction: true },
] as const;

const STATE_BY_GST_CODE = new Map(INDIA_STATE_OPTIONS.map((entry) => [entry.gstCode, entry]));

export const GST_REGISTRATION_OPTIONS: readonly {
  readonly value: GstRegistrationType;
  readonly label: string;
  readonly description: string;
}[] = [
  {
    value: "UNREGISTERED",
    label: "Unregistered",
    description: "No GSTIN on file. GSTIN is prohibited and cleared if previously configured.",
  },
  {
    value: "REGULAR",
    label: "Regular",
    description: "Standard GST registration. Valid 15-character GSTIN and matching state required.",
  },
  {
    value: "COMPOSITION",
    label: "Composition",
    description: "GST composition scheme. Valid 15-character GSTIN and matching state required.",
  },
] as const;

export const TAX_CLASS_OPTIONS: readonly {
  readonly value: ProductTaxClass;
  readonly label: string;
}[] = [
  { value: "STANDARD", label: "Standard" },
  { value: "REDUCED", label: "Reduced" },
  { value: "EXEMPT", label: "Exempt (0%)" },
  { value: "ZERO_RATED", label: "Zero-rated (0%)" },
] as const;

export const TAX_RULE_STATUS_OPTIONS: readonly {
  readonly value: TaxRuleStatus;
  readonly label: string;
}[] = [
  { value: "DRAFT", label: "Draft" },
  { value: "ACTIVE", label: "Active" },
  { value: "ARCHIVED", label: "Archived" },
] as const;

const GSTIN_PATTERN = /^[0-9]{2}[A-Z]{5}[0-9]{4}[A-Z]{1}[1-9A-Z]{1}Z[0-9A-Z]{1}$/;
const MOD36_ALPHABET = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ";
const FISCAL_SERIES_PATTERN = /^[A-Z0-9][A-Z0-9_-]{0,15}$/;
const EMAIL_PATTERN = /^[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+$/;
const HSN_PATTERN = /^(?:[0-9]{4}|[0-9]{6}|[0-9]{8})$/;
const PERCENT_DECIMAL_PATTERN = /^(?:0|[1-9][0-9]*)(?:\.[0-9]{1,2})?$/;

export function formatStateCodeLabel(code: string | undefined): string {
  if (!code) {
    return "Not configured";
  }
  const match = STATE_BY_GST_CODE.get(code.trim());
  if (!match) {
    return code;
  }
  return `${match.gstCode} — ${match.displayName} (${match.alphaCode})`;
}

export function getStateByGstCode(code: string | undefined): IndiaStateOption | undefined {
  if (!code) {
    return undefined;
  }
  return STATE_BY_GST_CODE.get(code.trim());
}

export function maskGstin(gstin: string | undefined): string {
  if (!gstin || gstin.trim().length === 0) {
    return "Not configured";
  }
  const trimmed = gstin.trim();
  if (trimmed.length < 6) {
    return "[MASKED]";
  }
  return `${trimmed.slice(0, 2)}**********${trimmed.slice(-3)}`;
}

export function hasDisallowedControlOrBidi(value: string): boolean {
  for (let i = 0; i < value.length; i += 1) {
    const code = value.charCodeAt(i);
    if (
      code <= 0x1f ||
      (code >= 0x7f && code <= 0x9f) ||
      (code >= 0x202a && code <= 0x202e) ||
      (code >= 0x2066 && code <= 0x2069) ||
      code === 0x200e ||
      code === 0x200f ||
      code === 0x061c
    ) {
      return true;
    }
  }
  return false;
}

export function computeGstinCheckDigit(prefix14: string): string | null {
  if (prefix14.length !== 14) {
    return null;
  }
  let sum = 0;
  for (let i = 0; i < 14; i += 1) {
    const ch = prefix14.charAt(i);
    const codePoint = MOD36_ALPHABET.indexOf(ch);
    if (codePoint < 0) {
      return null;
    }
    const factor = i % 2 === 0 ? 1 : 2;
    const product = codePoint * factor;
    sum += Math.floor(product / 36) + (product % 36);
  }
  const checkCodePoint = (36 - (sum % 36)) % 36;
  return MOD36_ALPHABET.charAt(checkCodePoint);
}

export function validateGstin(
  rawGstin: string,
):
  | { readonly ok: true; readonly normalized: string }
  | { readonly ok: false; readonly error: string } {
  const normalized = rawGstin.trim().normalize("NFC").toUpperCase();
  if (!normalized) {
    return { ok: false, error: "GSTIN is required." };
  }
  if (!GSTIN_PATTERN.test(normalized)) {
    return {
      ok: false,
      error: "GSTIN must be a valid 15-character uppercase Indian GST identification number.",
    };
  }
  const statePrefix = normalized.slice(0, 2);
  if (!STATE_BY_GST_CODE.has(statePrefix)) {
    return {
      ok: false,
      error: `GSTIN state code prefix '${statePrefix}' is not a supported India state/UT GST code.`,
    };
  }
  const expected = computeGstinCheckDigit(normalized.slice(0, 14));
  if (!expected || normalized.charAt(14) !== expected) {
    return { ok: false, error: "GSTIN check digit is invalid." };
  }
  return { ok: true, normalized };
}

export function formatGstRateBps(bps: number | undefined): string {
  if (bps === undefined || !Number.isSafeInteger(bps) || bps < 0) {
    return "—";
  }
  const whole = Math.floor(bps / 100);
  const frac = bps % 100;
  if (frac === 0) {
    return `${whole}%`;
  }
  const fracText = String(frac).padStart(2, "0").replace(/0+$/, "");
  return `${whole}.${fracText}%`;
}

export function formatBpsToPercentInput(bps: number | undefined): string {
  if (bps === undefined || !Number.isSafeInteger(bps) || bps < 0) {
    return "";
  }
  const whole = Math.floor(bps / 100);
  const frac = bps % 100;
  if (frac === 0) {
    return String(whole);
  }
  return `${whole}.${String(frac).padStart(2, "0").replace(/0+$/, "")}`;
}

export function parseGstRatePercentToBps(
  raw: string,
): { readonly ok: true; readonly bps: number } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: false, error: "Enter a GST rate percentage (for example, 0, 5, 12, or 18)." };
  }
  if (!PERCENT_DECIMAL_PATTERN.test(trimmed)) {
    return {
      ok: false,
      error: "Use a non-negative percentage with at most 2 decimal places (0 to 100).",
    };
  }
  const [wholePart = "0", fracPart = ""] = trimmed.split(".");
  const normalizedFrac = fracPart.padEnd(2, "0");
  const bpsBig = BigInt(wholePart) * 100n + BigInt(normalizedFrac);
  if (bpsBig < 0n || bpsBig > 10000n) {
    return { ok: false, error: "GST rate must be between 0% and 100%." };
  }
  return { ok: true, bps: Number(bpsBig) };
}

export function formatTaxTimestampIst(iso: string | undefined): string {
  if (!iso) {
    return "Open-ended";
  }
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) {
    return iso;
  }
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

export function formatTaxTimestampUtc(iso: string | undefined): string {
  if (!iso) {
    return "";
  }
  const parsed = new Date(iso);
  if (Number.isNaN(parsed.getTime())) {
    return iso;
  }
  return parsed.toISOString();
}

export function isoToDatetimeLocalInput(iso: string | undefined): string {
  if (!iso) {
    return "";
  }
  const date = new Date(iso);
  if (Number.isNaN(date.getTime())) {
    return "";
  }
  const pad = (n: number) => String(n).padStart(2, "0");
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
}

export function datetimeLocalInputToIso(raw: string): string | null {
  const trimmed = raw.trim();
  if (!trimmed) {
    return null;
  }
  const parsed = new Date(trimmed);
  if (Number.isNaN(parsed.getTime())) {
    return null;
  }
  return parsed.toISOString();
}

export function formatTaxClassLabel(taxClass: ProductTaxClass | undefined): string {
  switch (taxClass) {
    case "STANDARD":
      return "Standard";
    case "REDUCED":
      return "Reduced";
    case "EXEMPT":
      return "Exempt";
    case "ZERO_RATED":
      return "Zero-rated";
    default:
      return taxClass ?? "—";
  }
}

export function formatTaxRuleStatusLabel(status: TaxRuleStatus | undefined): string {
  switch (status) {
    case "DRAFT":
      return "Draft";
    case "ACTIVE":
      return "Active";
    case "ARCHIVED":
      return "Archived";
    default:
      return status ?? "—";
  }
}

export interface StoreSettingsFormState {
  readonly legalName: string;
  readonly supportEmail: string;
  readonly supportPhone: string;
  readonly grievanceOfficerName: string;
  readonly grievanceOfficerContact: string;
  readonly reservationTtlMinutes: string;
  readonly codEnabled: boolean;
}

export function settingsToStoreForm(settings: MerchantSettingsResponse): StoreSettingsFormState {
  return {
    legalName: settings.legalName ?? "",
    supportEmail: settings.supportEmail ?? "",
    supportPhone: settings.supportPhone ?? "",
    grievanceOfficerName: settings.grievanceOfficerName ?? "",
    grievanceOfficerContact: settings.grievanceOfficerContact ?? "",
    reservationTtlMinutes:
      settings.reservationTtlMinutes !== undefined ? String(settings.reservationTtlMinutes) : "15",
    codEnabled: Boolean(settings.codEnabled),
  };
}

function validateOptionalSingleLine(raw: string, label: string, maxLength: number): string | null {
  const trimmed = raw.trim().normalize("NFC");
  if (!trimmed) {
    return null;
  }
  if (trimmed.length > maxLength) {
    return `${label} must not exceed ${maxLength} characters.`;
  }
  if (hasDisallowedControlOrBidi(trimmed)) {
    return `${label} contains prohibited control or formatting characters.`;
  }
  return null;
}

export function validateStoreSettingsForm(form: StoreSettingsFormState): Record<string, string> {
  const errors: Record<string, string> = {};
  const legalErr = validateOptionalSingleLine(form.legalName, "Legal name", 160);
  if (legalErr) errors.legalName = legalErr;

  const emailTrimmed = form.supportEmail.trim().normalize("NFC");
  if (emailTrimmed) {
    const emailBaseErr = validateOptionalSingleLine(form.supportEmail, "Support email", 320);
    if (emailBaseErr) {
      errors.supportEmail = emailBaseErr;
    } else if (!EMAIL_PATTERN.test(emailTrimmed.toLowerCase())) {
      errors.supportEmail = "Enter a valid support email address.";
    }
  }

  const phoneErr = validateOptionalSingleLine(form.supportPhone, "Support phone", 32);
  if (phoneErr) errors.supportPhone = phoneErr;

  const grievanceNameErr = validateOptionalSingleLine(
    form.grievanceOfficerName,
    "Grievance officer name",
    120,
  );
  if (grievanceNameErr) errors.grievanceOfficerName = grievanceNameErr;

  const grievanceContactErr = validateOptionalSingleLine(
    form.grievanceOfficerContact,
    "Grievance officer contact",
    320,
  );
  if (grievanceContactErr) errors.grievanceOfficerContact = grievanceContactErr;

  const ttlTrimmed = form.reservationTtlMinutes.trim();
  if (!/^[0-9]+$/.test(ttlTrimmed)) {
    errors.reservationTtlMinutes = "Enter a whole number between 5 and 30 minutes.";
  } else {
    const ttl = Number.parseInt(ttlTrimmed, 10);
    if (!Number.isSafeInteger(ttl) || ttl < 5 || ttl > 30) {
      errors.reservationTtlMinutes = "Reservation TTL must be between 5 and 30 minutes.";
    }
  }

  return errors;
}

/**
 * Builds a PATCH payload containing ONLY changed non-tax fields so `STORE_SETTINGS_MANAGE`-only
 * roles never trigger the backend's dual `TAX_MANAGE` requirement.
 */
export function buildStoreSettingsPatch(
  current: MerchantSettingsResponse,
  form: StoreSettingsFormState,
): UpdateMerchantSettingsRequest {
  const patch: UpdateMerchantSettingsRequest = {};
  const nextLegal = form.legalName.trim().normalize("NFC");
  if (nextLegal !== (current.legalName ?? "")) {
    patch.legalName = nextLegal;
  }
  const nextEmail = form.supportEmail.trim().normalize("NFC").toLowerCase();
  if (nextEmail !== (current.supportEmail ?? "").toLowerCase()) {
    patch.supportEmail = nextEmail;
  }
  const nextPhone = form.supportPhone.trim().normalize("NFC");
  if (nextPhone !== (current.supportPhone ?? "")) {
    patch.supportPhone = nextPhone;
  }
  const nextGrievanceName = form.grievanceOfficerName.trim().normalize("NFC");
  if (nextGrievanceName !== (current.grievanceOfficerName ?? "")) {
    patch.grievanceOfficerName = nextGrievanceName;
  }
  const nextGrievanceContact = form.grievanceOfficerContact.trim().normalize("NFC");
  if (nextGrievanceContact !== (current.grievanceOfficerContact ?? "")) {
    patch.grievanceOfficerContact = nextGrievanceContact;
  }
  const nextTtl = Number.parseInt(form.reservationTtlMinutes.trim(), 10);
  if (Number.isSafeInteger(nextTtl) && nextTtl !== current.reservationTtlMinutes) {
    patch.reservationTtlMinutes = nextTtl;
  }
  if (form.codEnabled !== Boolean(current.codEnabled)) {
    patch.codEnabled = form.codEnabled;
  }
  return patch;
}

export interface GstSettingsFormState {
  readonly gstRegistrationType: GstRegistrationType;
  readonly gstin: string;
  readonly registeredStateCode: string;
  readonly taxInclusivePricing: boolean;
  readonly fiscalSeries: string;
}

export function settingsToGstForm(settings: MerchantSettingsResponse): GstSettingsFormState {
  return {
    gstRegistrationType: settings.gstRegistrationType ?? "UNREGISTERED",
    gstin: settings.gstin ?? "",
    registeredStateCode: settings.registeredStateCode ?? "",
    taxInclusivePricing: settings.taxInclusivePricing ?? true,
    fiscalSeries: settings.fiscalSeries ?? "INV",
  };
}

export function validateGstSettingsForm(form: GstSettingsFormState): Record<string, string> {
  const errors: Record<string, string> = {};
  const seriesNormalized = form.fiscalSeries.trim().normalize("NFC").toUpperCase();
  if (!seriesNormalized) {
    errors.fiscalSeries = "Fiscal invoice series is required.";
  } else if (!FISCAL_SERIES_PATTERN.test(seriesNormalized)) {
    errors.fiscalSeries =
      "Use 1 to 16 uppercase letters, digits, hyphens (-), or underscores (_), starting with a letter or digit.";
  }

  if (form.gstRegistrationType === "UNREGISTERED") {
    if (form.registeredStateCode && !STATE_BY_GST_CODE.has(form.registeredStateCode.trim())) {
      errors.registeredStateCode = "Select a valid India state or UT code.";
    }
    return errors;
  }

  const gstinResult = validateGstin(form.gstin);
  if (!gstinResult.ok) {
    errors.gstin = gstinResult.error;
  }

  const stateTrimmed = form.registeredStateCode.trim();
  if (!stateTrimmed) {
    errors.registeredStateCode = `Registered state code is required when GST registration is ${form.gstRegistrationType}.`;
  } else if (!STATE_BY_GST_CODE.has(stateTrimmed)) {
    errors.registeredStateCode = "Select a valid India state or UT code.";
  } else if (gstinResult.ok && gstinResult.normalized.slice(0, 2) !== stateTrimmed) {
    errors.registeredStateCode = `Registered state code '${stateTrimmed}' does not match GSTIN state prefix '${gstinResult.normalized.slice(0, 2)}'.`;
  }

  return errors;
}

/**
 * Builds a PATCH payload containing ONLY changed GST/tax settings fields, respecting mutual
 * exclusivity between `gstin`/`clearGstin` and `registeredStateCode`/`clearRegisteredStateCode`.
 */
export function buildGstSettingsPatch(
  current: MerchantSettingsResponse,
  form: GstSettingsFormState,
): UpdateMerchantSettingsRequest {
  const patch: UpdateMerchantSettingsRequest = {};
  const currentMode = current.gstRegistrationType ?? "UNREGISTERED";
  if (form.gstRegistrationType !== currentMode) {
    patch.gstRegistrationType = form.gstRegistrationType;
  }

  if (form.gstRegistrationType === "UNREGISTERED") {
    if (current.gstin) {
      patch.clearGstin = true;
    }
  } else {
    const nextGstin = form.gstin.trim().normalize("NFC").toUpperCase();
    if (nextGstin !== (current.gstin ?? "").toUpperCase()) {
      patch.gstin = nextGstin;
    }
  }

  const nextState = form.registeredStateCode.trim();
  const currentState = current.registeredStateCode ?? "";
  if (nextState !== currentState) {
    if (!nextState && currentState) {
      patch.clearRegisteredStateCode = true;
    } else if (nextState) {
      patch.registeredStateCode = nextState;
    }
  }

  if (form.taxInclusivePricing !== Boolean(current.taxInclusivePricing)) {
    patch.taxInclusivePricing = form.taxInclusivePricing;
  }

  const nextSeries = form.fiscalSeries.trim().normalize("NFC").toUpperCase();
  if (nextSeries !== (current.fiscalSeries ?? "").toUpperCase()) {
    patch.fiscalSeries = nextSeries;
  }

  return patch;
}

export interface TaxRuleFormState {
  readonly taxClass: ProductTaxClass;
  readonly hsnCode: string;
  readonly minUnitPriceInr: string;
  readonly maxUnitPriceInr: string;
  readonly gstRatePercent: string;
  readonly effectiveFromLocal: string;
  readonly effectiveToLocal: string;
  readonly status: TaxRuleStatus;
}

export function createEmptyTaxRuleForm(now = new Date()): TaxRuleFormState {
  const nextMinute = new Date(now.getTime() + 60_000);
  nextMinute.setSeconds(0, 0);
  return {
    taxClass: "STANDARD",
    hsnCode: "",
    minUnitPriceInr: "0.00",
    maxUnitPriceInr: "",
    gstRatePercent: "18",
    effectiveFromLocal: isoToDatetimeLocalInput(nextMinute.toISOString()),
    effectiveToLocal: "",
    status: "ACTIVE",
  };
}

export function taxRuleToForm(rule: TaxRuleResponse): TaxRuleFormState {
  return {
    taxClass: rule.taxClass ?? "STANDARD",
    hsnCode: rule.hsnCode ?? "",
    minUnitPriceInr: formatPaiseToInput(rule.minUnitPricePaise ?? 0),
    maxUnitPriceInr:
      rule.maxUnitPricePaise !== undefined && rule.maxUnitPricePaise !== null
        ? formatPaiseToInput(rule.maxUnitPricePaise)
        : "",
    gstRatePercent: formatBpsToPercentInput(rule.gstRateBps ?? 0),
    effectiveFromLocal: isoToDatetimeLocalInput(rule.effectiveFrom),
    effectiveToLocal: isoToDatetimeLocalInput(rule.effectiveTo),
    status: rule.status ?? "DRAFT",
  };
}

export interface TaxRuleLockState {
  readonly isArchived: boolean;
  readonly isAlreadyEffective: boolean;
  readonly isExpiredActive: boolean;
  readonly canRevertToDraft: boolean;
}

export function getTaxRuleLockState(
  rule: TaxRuleResponse | null,
  nowMs = Date.now(),
): TaxRuleLockState {
  if (!rule) {
    return {
      isArchived: false,
      isAlreadyEffective: false,
      isExpiredActive: false,
      canRevertToDraft: true,
    };
  }
  const isArchived = rule.status === "ARCHIVED";
  const isActive = rule.status === "ACTIVE";
  const effFromMs = rule.effectiveFrom ? Date.parse(rule.effectiveFrom) : Number.POSITIVE_INFINITY;
  const effToMs = rule.effectiveTo ? Date.parse(rule.effectiveTo) : Number.POSITIVE_INFINITY;
  const isAlreadyEffective = isActive && Number.isFinite(effFromMs) && effFromMs <= nowMs;
  const isExpiredActive = isActive && Number.isFinite(effToMs) && effToMs <= nowMs;
  return {
    isArchived,
    isAlreadyEffective,
    isExpiredActive,
    canRevertToDraft: !isActive && !isArchived,
  };
}

export function validateTaxRuleForm(
  form: TaxRuleFormState,
  options: {
    readonly existingRule: TaxRuleResponse | null;
    readonly lockState: TaxRuleLockState;
    readonly nowMs?: number;
  },
): {
  readonly errors: Record<string, string>;
  readonly minUnitPricePaise?: number;
  readonly maxUnitPricePaise?: number | null;
  readonly gstRateBps?: number;
  readonly effectiveFromIso?: string;
  readonly effectiveToIso?: string | null;
  readonly hsnCode?: string | null;
} {
  const errors: Record<string, string> = {};
  const nowMs = options.nowMs ?? Date.now();

  if (options.lockState.isArchived) {
    return { errors: { form: "Archived tax rules are immutable historical records." } };
  }

  let hsnCode: string | null = null;
  const hsnTrimmed = form.hsnCode.trim();
  if (hsnTrimmed) {
    if (!HSN_PATTERN.test(hsnTrimmed)) {
      errors.hsnCode = "HSN code must be 4, 6, or 8 digits (or leave blank for class default).";
    } else {
      hsnCode = hsnTrimmed;
    }
  }

  const minResult = parseInrToPaise(form.minUnitPriceInr, { allowZero: true });
  let minUnitPricePaise: number | undefined;
  if (!minResult.ok) {
    errors.minUnitPriceInr = minResult.error;
  } else {
    minUnitPricePaise = minResult.paise;
  }

  let maxUnitPricePaise: number | null = null;
  if (form.maxUnitPriceInr.trim()) {
    const maxResult = parseInrToPaise(form.maxUnitPriceInr, { allowZero: true });
    if (!maxResult.ok) {
      errors.maxUnitPriceInr = maxResult.error;
    } else {
      maxUnitPricePaise = maxResult.paise;
      if (minUnitPricePaise !== undefined && maxUnitPricePaise < minUnitPricePaise) {
        errors.maxUnitPriceInr =
          "Maximum unit price must be greater than or equal to minimum unit price.";
      }
    }
  }

  const rateResult = parseGstRatePercentToBps(form.gstRatePercent);
  let gstRateBps: number | undefined;
  if (!rateResult.ok) {
    errors.gstRatePercent = rateResult.error;
  } else {
    gstRateBps = rateResult.bps;
    if ((form.taxClass === "EXEMPT" || form.taxClass === "ZERO_RATED") && gstRateBps !== 0) {
      errors.gstRatePercent = "Exempt and zero-rated tax rules must use a 0% GST rate.";
    }
  }

  const effectiveFromIso = datetimeLocalInputToIso(form.effectiveFromLocal);
  if (!effectiveFromIso) {
    errors.effectiveFromLocal = "Effective start date and time is required.";
  }

  let effectiveToIso: string | null = null;
  if (form.effectiveToLocal.trim()) {
    const parsedEnd = datetimeLocalInputToIso(form.effectiveToLocal);
    if (!parsedEnd) {
      errors.effectiveToLocal = "Enter a valid effective end date and time.";
    } else {
      effectiveToIso = parsedEnd;
      if (effectiveFromIso && Date.parse(effectiveToIso) <= Date.parse(effectiveFromIso)) {
        errors.effectiveToLocal = "Effective end time must be strictly after effective start time.";
      }
      if (
        options.lockState.isAlreadyEffective &&
        !options.lockState.isExpiredActive &&
        Date.parse(effectiveToIso) < nowMs &&
        effectiveToIso !== (options.existingRule?.effectiveTo ?? null)
      ) {
        errors.effectiveToLocal =
          "Effective end time cannot be placed in the past for an already-effective active rule.";
      }
    }
  }

  if (!options.existingRule && form.status === "ARCHIVED") {
    errors.status = "Tax rules cannot be created directly in Archived status.";
  } else if (!options.lockState.canRevertToDraft && form.status === "DRAFT") {
    errors.status = "Active tax rules cannot revert to Draft.";
  }

  return {
    errors,
    minUnitPricePaise,
    maxUnitPricePaise,
    gstRateBps,
    effectiveFromIso: effectiveFromIso ?? undefined,
    effectiveToIso,
    hsnCode,
  };
}
