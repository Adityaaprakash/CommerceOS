import type { CouponResponse, PromotionRuleDto } from "@commerceos/api-client";
import { parseInrToPaise } from "../catalog/validation/catalog-money";
import { formatOrderMoney, formatOrderTimestamp, type BadgeTone } from "../orders/order-format";
import type { CouponDiscountTypeValue, CouponStatusValue } from "./api/coupons-api";

export const COUPON_PAGE_SIZE_OPTIONS = [10, 20, 50] as const;
export const COUPON_CODE_MIN_LENGTH = 3;
export const COUPON_CODE_MAX_LENGTH = 32;
export const COUPON_NAME_MAX_LENGTH = 120;
export const COUPON_DESCRIPTION_MAX_LENGTH = 500;
export const COUPON_MAX_RULES = 200;

const CODE_REGEX = /^[A-Z0-9][A-Z0-9_-]{2,31}$/;
const FILTER_CODE_REGEX = /^[A-Z0-9_-]+$/;
const PERCENT_REGEX = /^\d{1,3}(?:\.\d{1,2})?$/;

export const COUPON_STATUS_OPTIONS: readonly {
  readonly value: CouponStatusValue;
  readonly label: string;
}[] = [
  { value: "DRAFT", label: "Draft" },
  { value: "ACTIVE", label: "Active" },
  { value: "ARCHIVED", label: "Archived" },
];

export const COUPON_DISCOUNT_TYPE_OPTIONS: readonly {
  readonly value: CouponDiscountTypeValue;
  readonly label: string;
}[] = [
  { value: "FIXED", label: "Fixed amount (₹)" },
  { value: "PERCENTAGE", label: "Percentage (%)" },
  { value: "FREE_SHIPPING", label: "Free shipping" },
];

export const PROMOTION_RULE_TYPE_OPTIONS: readonly {
  readonly value: PromotionRuleDto["ruleType"];
  readonly label: string;
}[] = [
  { value: "INCLUDE_PRODUCT", label: "Include product" },
  { value: "EXCLUDE_PRODUCT", label: "Exclude product" },
  { value: "INCLUDE_COLLECTION", label: "Include collection" },
  { value: "EXCLUDE_COLLECTION", label: "Exclude collection" },
];

export function getCouponStatusMeta(status: CouponResponse["status"]): {
  readonly label: string;
  readonly tone: BadgeTone;
} {
  if (status === "ACTIVE") return { label: "Active", tone: "success" };
  if (status === "DRAFT") return { label: "Draft", tone: "warning" };
  if (status === "ARCHIVED") return { label: "Archived", tone: "neutral" };
  return { label: status ?? "Unknown", tone: "neutral" };
}

export function getCouponScheduleBadge(
  coupon: Pick<CouponResponse, "status" | "validFrom" | "validUntil">,
  nowMs = Date.now(),
): { readonly label: string; readonly tone: BadgeTone } | null {
  if (coupon.status !== "ACTIVE") return null;
  if (coupon.validUntil) {
    const endMs = Date.parse(coupon.validUntil);
    if (!Number.isNaN(endMs) && endMs <= nowMs) {
      return { label: "Expired", tone: "danger" };
    }
  }
  if (coupon.validFrom) {
    const startMs = Date.parse(coupon.validFrom);
    if (!Number.isNaN(startMs) && startMs > nowMs) {
      return { label: "Scheduled", tone: "info" };
    }
  }
  return null;
}

export function formatCouponDiscountType(type: CouponResponse["discountType"]): string {
  if (type === "FIXED") return "Fixed amount";
  if (type === "PERCENTAGE") return "Percentage";
  if (type === "FREE_SHIPPING") return "Free shipping";
  return type ?? "—";
}

export function formatBpsAsPercent(bps: number | undefined): string {
  if (typeof bps !== "number" || !Number.isFinite(bps)) return "—";
  const whole = Math.floor(bps / 100);
  const frac = bps % 100;
  return frac === 0 ? `${whole}%` : `${whole}.${String(frac).padStart(2, "0").replace(/0$/, "")}%`;
}

export function formatBpsToInput(bps: number | undefined): string {
  if (typeof bps !== "number" || !Number.isSafeInteger(bps) || bps <= 0) return "";
  const whole = Math.floor(bps / 100);
  const frac = bps % 100;
  return frac === 0 ? String(whole) : `${whole}.${String(frac).padStart(2, "0").replace(/0$/, "")}`;
}

export function parsePercentToBps(
  raw: string,
): { readonly ok: true; readonly bps: number } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!trimmed) {
    return { ok: false, error: "Enter a percentage discount (up to 2 decimal places)." };
  }
  if (!PERCENT_REGEX.test(trimmed)) {
    return {
      ok: false,
      error: "Percentage must be a positive number between 0.01 and 100 (at most 2 decimals).",
    };
  }
  const [wholePart, fracPart = ""] = trimmed.split(".");
  const whole = Number.parseInt(wholePart ?? "0", 10);
  const frac = Number.parseInt(fracPart.padEnd(2, "0"), 10);
  const bps = whole * 100 + frac;
  if (!Number.isSafeInteger(bps) || bps < 1 || bps > 10_000) {
    return { ok: false, error: "Percentage discount must be between 0.01% and 100%." };
  }
  return { ok: true, bps };
}

export function formatCouponBenefit(coupon: CouponResponse): string {
  const currency = coupon.currency ?? "INR";
  if (coupon.discountType === "FREE_SHIPPING") {
    return "Free shipping";
  }
  if (coupon.discountType === "FIXED") {
    return `${formatOrderMoney(coupon.discountAmountPaise ?? 0, currency)} off`;
  }
  if (coupon.discountType === "PERCENTAGE") {
    const pct = formatBpsAsPercent(coupon.discountRateBps);
    return coupon.maxDiscountPaise
      ? `${pct} off (max ${formatOrderMoney(coupon.maxDiscountPaise, currency)})`
      : `${pct} off`;
  }
  return "—";
}

export function formatCouponTimestamp(iso: string | null | undefined): string {
  return formatOrderTimestamp(iso);
}

export function validateCouponCodeInput(
  raw: string,
): { readonly ok: true; readonly code: string } | { readonly ok: false; readonly error: string } {
  const upper = raw.trim().toUpperCase();
  if (!upper) return { ok: false, error: "Coupon code is required." };
  if (upper.length < COUPON_CODE_MIN_LENGTH || upper.length > COUPON_CODE_MAX_LENGTH) {
    return {
      ok: false,
      error: `Coupon code must be ${COUPON_CODE_MIN_LENGTH}–${COUPON_CODE_MAX_LENGTH} characters.`,
    };
  }
  if (!CODE_REGEX.test(upper)) {
    return {
      ok: false,
      error: "Start with A–Z or 0–9 and use only A–Z, 0–9, '-', or '_'.",
    };
  }
  return { ok: true, code: upper };
}

export function validateOptionalCodeFilterInput(
  raw: string,
): { readonly ok: true; readonly value?: string } | { readonly ok: false; readonly error: string } {
  const upper = raw.trim().toUpperCase();
  if (!upper) return { ok: true };
  if (upper.length > COUPON_CODE_MAX_LENGTH || !FILTER_CODE_REGEX.test(upper)) {
    return {
      ok: false,
      error: "Search filter accepts ASCII A–Z, 0–9, '-', or '_' up to 32 characters.",
    };
  }
  return { ok: true, value: upper };
}

/**
 * Formats an ISO UTC instant as `YYYY-MM-DDTHH:mm` in Asia/Kolkata (IST, UTC+05:30)
 * so merchants always author coupon schedules explicitly in IST without local browser drift.
 */
export function isoUtcToIstDateTimeInput(iso: string | undefined): string {
  if (!iso) return "";
  const ms = Date.parse(iso);
  if (Number.isNaN(ms)) return "";
  const istMs = ms + 330 * 60 * 1000;
  return new Date(istMs).toISOString().slice(0, 16);
}

/**
 * Parses an explicit IST (`UTC+05:30`) `YYYY-MM-DDTHH:mm` value back into canonical ISO UTC.
 */
export function istDateTimeInputToIsoUtc(
  raw: string,
): { readonly ok: true; readonly iso: string } | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(trimmed)) {
    return { ok: false, error: "Enter a valid date and time in IST (YYYY-MM-DDTHH:mm)." };
  }
  const withOffset = `${trimmed}:00+05:30`;
  const parsed = Date.parse(withOffset);
  if (Number.isNaN(parsed)) {
    return { ok: false, error: "Invalid IST date/time value." };
  }
  return { ok: true, iso: new Date(parsed).toISOString() };
}

export function validatePositiveOptionalInt(
  raw: string,
  label: string,
  minAllowed = 1,
):
  | { readonly ok: true; readonly value: number | undefined }
  | { readonly ok: false; readonly error: string } {
  const trimmed = raw.trim();
  if (!trimmed) return { ok: true, value: undefined };
  if (!/^\d+$/.test(trimmed)) {
    return { ok: false, error: `${label} must be a whole integer.` };
  }
  const num = Number.parseInt(trimmed, 10);
  if (!Number.isSafeInteger(num) || num < minAllowed) {
    return { ok: false, error: `${label} must be at least ${minAllowed}.` };
  }
  return { ok: true, value: num };
}

export function validateCouponAmountFields(input: {
  readonly discountType: CouponDiscountTypeValue;
  readonly fixedAmount: string;
  readonly percentValue: string;
  readonly maxDiscount: string;
  readonly minSubtotal: string;
}):
  | {
      readonly ok: true;
      readonly discountAmountPaise?: number;
      readonly discountRateBps?: number;
      readonly maxDiscountPaise?: number;
      readonly minSubtotalPaise?: number;
    }
  | { readonly ok: false; readonly error: string } {
  let discountAmountPaise: number | undefined;
  let discountRateBps: number | undefined;
  let maxDiscountPaise: number | undefined;

  if (input.discountType === "FIXED") {
    const parsed = parseInrToPaise(input.fixedAmount, { allowZero: false });
    if (!parsed.ok) return { ok: false, error: `Fixed discount: ${parsed.error}` };
    discountAmountPaise = parsed.paise;
  } else if (input.discountType === "PERCENTAGE") {
    const parsed = parsePercentToBps(input.percentValue);
    if (!parsed.ok) return { ok: false, error: parsed.error };
    discountRateBps = parsed.bps;
    if (input.maxDiscount.trim()) {
      const maxParsed = parseInrToPaise(input.maxDiscount, { allowZero: false });
      if (!maxParsed.ok) return { ok: false, error: `Max discount cap: ${maxParsed.error}` };
      maxDiscountPaise = maxParsed.paise;
    }
  }

  let minSubtotalPaise: number | undefined;
  if (input.minSubtotal.trim()) {
    const minParsed = parseInrToPaise(input.minSubtotal, { allowZero: true });
    if (!minParsed.ok) return { ok: false, error: `Minimum subtotal: ${minParsed.error}` };
    minSubtotalPaise = minParsed.paise;
  }

  return {
    ok: true,
    discountAmountPaise,
    discountRateBps,
    maxDiscountPaise,
    minSubtotalPaise,
  };
}

export function validatePromotionRulesClient(
  appliesToAll: boolean,
  rules: readonly PromotionRuleDto[],
): { readonly ok: true } | { readonly ok: false; readonly error: string } {
  if (rules.length > COUPON_MAX_RULES) {
    return { ok: false, error: `At most ${COUPON_MAX_RULES} scope rules are supported.` };
  }
  const incProd = new Set<string>();
  const excProd = new Set<string>();
  const incCol = new Set<string>();
  const excCol = new Set<string>();
  for (const r of rules) {
    if (r.ruleType === "INCLUDE_PRODUCT" || r.ruleType === "EXCLUDE_PRODUCT") {
      const id = r.productId?.trim();
      if (!id) return { ok: false, error: "Select a product for every product rule." };
      const target = r.ruleType === "INCLUDE_PRODUCT" ? incProd : excProd;
      const opposite = r.ruleType === "INCLUDE_PRODUCT" ? excProd : incProd;
      if (target.has(id)) return { ok: false, error: "Duplicate product rule detected." };
      if (opposite.has(id)) {
        return { ok: false, error: "A product cannot be both included and excluded." };
      }
      target.add(id);
    } else {
      const id = r.collectionId?.trim();
      if (!id) return { ok: false, error: "Select a collection for every collection rule." };
      const target = r.ruleType === "INCLUDE_COLLECTION" ? incCol : excCol;
      const opposite = r.ruleType === "INCLUDE_COLLECTION" ? excCol : incCol;
      if (target.has(id)) return { ok: false, error: "Duplicate collection rule detected." };
      if (opposite.has(id)) {
        return { ok: false, error: "A collection cannot be both included and excluded." };
      }
      target.add(id);
    }
  }
  if (!appliesToAll && incProd.size === 0 && incCol.size === 0) {
    return {
      ok: false,
      error: "Scoped coupons require at least one Include product or Include collection rule.",
    };
  }
  return { ok: true };
}
